#version 430 core

#moj_import <mementoinabyss:lod_ray.glsl>
#moj_import <mementoinabyss:lod_shading.glsl>

// Each pass specializes the same traversal. The first one stops at the first
// non-air hit. A water ray resumes at that brick, never at the camera.
// Move to the exact exit of an axis-aligned region. Integer ownership of the crossed face
// avoids adding an epsilon that would skip thin hits or stall at negative coordinates.
void advance(Ray ray, ivec3 lo, ivec3 hi, inout Cursor c) {
    vec3 boundary = mix(vec3(lo), vec3(hi), greaterThan(ray.stepDir, ivec3(0)));
    vec3 exits = (boundary - rayOrigin) * ray.inv;
    exits = mix(exits, vec3(1e30), equal(ray.stepDir, ivec3(0)));
    float next = min(exits.x, min(exits.y, exits.z));
    c.axis = next == exits.x ? 0 : next == exits.y ? 1 : 2;
    c.t = max(c.t, next);
    ivec3 block = ivec3(floor(rayOrigin + ray.dir * c.t));
    c.block = clamp(block, lo, hi - 1);
    for (int axis = 0; axis < 3; axis++) {
        if (exits[axis] == next)
            c.block[axis] = ray.stepDir[axis] > 0 ? hi[axis] : lo[axis] - 1;
    }
}

#ifndef LOD_ENTRY
// Clip a cell's occupied vertical interval against this HDDA step. Only a completely
// filled brick may use the entire brick span, even when every material ID is identical.
bool clipFluid(Ray ray, uint info, int cell, inout Cursor hit, inout float exitT) {
    if ((info & 4095u) == uint(min(cell, 16) * 9)) return true;
    float base = float(hit.block.y & -cell);
    float unit = float(max(1, cell >> 4));
    float bottom = base + float((info >> 8u) & 15u) * unit;
    float top = base + float(info & 255u) * unit / 9.0;
    if (ray.stepDir.y == 0) return rayOrigin.y >= bottom && rayOrigin.y < top;
    vec2 planes = (vec2(bottom, top) - rayOrigin.y) * ray.inv.y;
    float enter = min(planes.x, planes.y);
    exitT = min(exitT, max(planes.x, planes.y));
    if (enter > hit.t) {
        hit.t = enter;
        hit.axis = 1;
    }
    return hit.t < exitT;
}

// The traversal mask skips native sections, but their retained voxels can tell us that a
// section boundary is inside the same lake. Do not draw a second water face at view distance.
bool waterBehind(Ray ray, Cursor hit) {
    ivec3 p = hit.block;
    p[hit.axis] -= ray.stepDir[hit.axis];
    if (p.y < 0 || p.y >= Grid.z || (p[hit.axis] >> 4) == (hit.block[hit.axis] >> 4)) return false;
    Brick b = brickAt(p, currentLevel);
    if (b.cell == 0) return false;
    uint info = geometryInfo(materialAt(b, voxelIndex(p, b.cell)));
    if ((info & WATER) == 0u) return false;
    float y = rayOrigin.y + ray.dir.y * hit.t - float(p.y & -b.cell);
    y /= float(max(1, b.cell >> 4));
    return y >= float((info >> 8u) & 15u) && y <= float(info & 255u) / 9.0;
}

// Full cells can skip a homogeneous sub-brick. Partially filled cells always
// intersect the actual waterline, even if their material IDs are identical.
int fluidStep(Brick brick, int octant, ivec3 p, int level) {
    if (brick.tag >= 0 || (brick.tag & 0x00400000) != 0) return 8 * brick.cell;
    int offset = mixedStart(brick.tag) + 384;
    if ((words[offset + 2] & (1u << octant)) != 0u) return 4 * brick.cell;
    ivec3 group = (p >> (level + 1)) & 3;
    int bit = group.x + group.z * 4 + group.y * 16;
    return (words[offset + (bit >> 5)] & (1u << (bit & 31))) != 0u ? 2 * brick.cell : brick.cell;
}

float waterStart = 0.0;
float waterEnd = -1.0;
bool underwater;
#ifdef LOD_INTERVAL
uvec4 waterHit;
bool multiple = false;

void rememberSurface(Ray ray, Cursor hit, int cell, uint id, bool exiting) {
    waterHit = packHit(hit, id);
    waterHit.z &= ~(15u << 6);
    if (underwater && !exiting) waterHit.z |= 64u;
    if (exiting) waterHit.z |= 128u;
}
#else
vec4 front = vec4(0.0);
float surfaceDepth = 0.0;
vec4 surface;

void finishWater() {
    if (waterEnd < 0.0) return;
    front += (1.0 - front.a) * waterColor(surface, waterEnd - waterStart);
    waterEnd = -1.0;
}

void rememberSurface(Ray ray, Cursor hit, int cell, uint id, bool exiting) {
    if (front.a == 0.0) surfaceDepth = hitDepth(hit.t);
    surface = fluidColor(ray, hit, cell, id, exiting);
    if (underwater && !exiting) surface.a = 0.0;
}
#endif
#endif

uint trace(Ray ray, float end, inout Cursor c) {
    // Perspective projection scales one camera-parallel block by focalPixels / clip.w.
    // Select the coarsest voxel fitting the pixel budget, even on oblique rays.
    vec2 maxEdge = viewDepth * (Settings.x / focalPixels);
    for (int i = 0; i < 640 && c.t < end; i++) {
        if (c.block.y < 0 || c.block.y >= Grid.z) break;
        ivec3 local = (c.block >> 4) - centerSection + 32;
        bool nearby = all(lessThan(uvec3(local), uvec3(GRID_SIDE)));
        int index = gridIndex(local);
        if (nearby) {
            uint box = gridWords[boxIndex(activeSource, index)];
            if ((box & EMPTY_BOX) != 0u) {
                ivec3 base = c.block & -16;
                ivec3 low = ivec3((uvec3(box) >> uvec3(0, 10, 20)) & 31u);
                ivec3 high = ivec3((uvec3(box) >> uvec3(5, 15, 25)) & 31u);
                advance(ray, base - 16 * low * max(-ray.stepDir, ivec3(0)),
                        base + 16 + 16 * high * max(ray.stepDir, ivec3(0)), c);
                currentLevel = 0;
                continue;
            }
        } else if (c.t < 1152.0 && nativeSection(table, sectionAt(c.block, 0))) {
            currentLevel = 0;
            ivec3 low = c.block & -16;
            advance(ray, low, low + 16, c);
            continue;
        }
        float edge = max(1.0, maxEdge.x + c.t * maxEdge.y);
        int level = min(levelCount - 1, findMSB(int(edge)));
        // Dither at the parent voxel scale, anchored to integer world space.
        // One traversal per ray. A missing child can borrow any resident ancestor.
        if (level + 1 < levelCount) {
            float coverage = edge / float(2 << level);
            if (coverage > 0.80) {
                ivec3 world = c.block + ivec3(Grid.x,0,Grid.y) * 16;
                uvec3 cellPos = uvec3(world >> (level + 1));
                uint h = cellPos.x * 0x8da6b343u ^ cellPos.y * 0xd8163841u ^ cellPos.z * 0xcb1ab31fu;
                h ^= h >> 16u;
                if (float(h & 65535u) < smoothstep(0.80, 1.0, coverage) * 65536.0) level++;
            }
        }

        uint path = nearby && level < 4 ? gridWords[pathIndex(activeSource, index, level)]
                : selectPath(table, sectionAt(c.block, 0), level, levelCount, ivec4(0));
        int slot = int(path & 0xffffffu);
        level = int(path >> 24) & 7;
        int span = 1 << (int(path >> 27) & 15);
        incomingLevel = currentLevel;
        brickEntry = c.t;
        currentLevel = slot == 0 ? -1 : level;
        ivec3 lo = c.block & -span;
        ivec3 hi = lo + span;
        if ((path & AIR) != 0u) {
            advance(ray, lo, hi, c);
            continue;
        }
        Brick brick = readBrick(c.block, level, (slot - 1) * 10 + 1);
        int cell = brick.cell;
#ifdef LOD_ENTRY
        Cursor entry = c;
#endif
        int mask = (brick.tag >> 23) & 255;
        bool same = brick.tag >= 0 || (brick.tag & 0x00400000) != 0;
        if (brick.tag >= 0 ? (brick.tag & 65535) == 0 : mask == 0) {
            advance(ray, lo, hi, c);
            continue;
        }
        int halfSpan = 4 * cell;
        for (int j = 0; j < 24 && c.t < end; j++) {
            ivec3 upper = ivec3(notEqual(c.block & halfSpan, ivec3(0)));
            int octant = (upper.y << 2) | (upper.z << 1) | upper.x;
            int stepSize = halfSpan;
            uint id = 0u, info = 0u;
            if (same || (mask & (1 << octant)) != 0) {
                id = materialAt(brick, voxelIndex(c.block, cell));
                info = geometryInfo(id);
                if (id != 0u && info == 0u) return id;
                if (info == CUTOUT) {
                    if (leafHit(ray, c, cell, id)) return id;
                    info = 0u;
                }
                stepSize = cell;
#ifdef LOD_ENTRY
                if (info != 0u) {
                    c = entry;
                    return id;
                }
#else
                if ((info & 4095u) == uint(min(cell, 16) * 9))
                    stepSize = fluidStep(brick, octant, c.block, level);
#endif
            }
            Cursor hit = c;
            float entryT = c.t;
            stepSize = min(stepSize, span);
            ivec3 base = c.block & -stepSize;
            advance(ray, base, base + stepSize, c);
#ifndef LOD_ENTRY
            float exitT = min(c.t, end);
            uint bed = (info >> 12u) & 65535u;
            if (bed != 0u) {
                float floorY = float((hit.block.y & -cell) + int((info >> 8u) & 15u) * max(1, cell >> 4));
                if (rayOrigin.y + hit.t * ray.dir.y < floorY) {
                    c = hit;
                    return bed;
                }
                if (ray.stepDir.y >= 0 || (floorY - rayOrigin.y) * ray.inv.y >= exitT) bed = 0u;
            }
            if (info != 0u && clipFluid(ray, info, cell, hit, exitT)) {
                if ((info & LAVA) != 0u) {
                    c = hit;
                    return id;
                }
                // A deferred pack needs the closest visible water boundary and the first
                // opaque surface behind it, even beyond the vanilla attenuation cutoff.
                bool keepSurface = false;
#ifdef LOD_INTERVAL
                keepSurface = Sampling.w != 0.0 && waterEnd >= 0.0 && (waterHit.z & 64u) == 0u;
#endif
                if (hit.t > waterEnd + 0.00025 && !keepSurface) {
#ifdef LOD_INTERVAL
                    if (waterEnd >= 0.0 && Sampling.w == 0.0) {
                        multiple = true;
                        return 0u;
                    }
#else
                    finishWater();
#endif
                    waterStart = hit.t;
                    underwater = hit.t == first || (hit.t == entryT && waterBehind(ray, hit));
                    rememberSurface(ray, hit, cell, id, false);
                }
                if (!keepSurface && underwater && ray.stepDir.y > 0 && exitT < min(c.t, end))
                    rememberSurface(ray, Cursor(hit.block, exitT, 1), cell, id, true);
                waterEnd = exitT;
                if (Sampling.w == 0.0 && waterEnd - waterStart > 66.0) return 0u;
            }
            if (bed != 0u) {
                c = hit;
                c.t = exitT;
                c.axis = 1;
                return bed;
            }
#endif
            if (any(lessThan(c.block, lo)) || any(greaterThanEqual(c.block, hi))) break;
        }
    }
    return 0u;
}

Cursor beginInterval(Ray ray, float enter) {
    vec3 start = rayOrigin + ray.dir * enter;
    ivec3 block = ivec3(mix(floor(start), ceil(start)-1.0, lessThan(ray.dir,vec3(0.0))));
    block.y = clamp(block.y,0,Grid.z-1);
    return Cursor(block, enter, 1);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    int index = rayIndex(p);
#ifdef LOD_ENTRY
    hits[index] = uvec4(0u);
#else
    uvec4 entry = hits[index];
#ifdef LOD_INTERVAL
    if ((entry.z & WET) == 0u) return;
#else
    if ((entry.z & COMPLEX) == 0u) return;
#endif
#endif

    float scene;
    Ray ray = traceRay(p, scene);
    float limit = 1e30;
    if (scene < 1.0) {
        if (Sampling.w != 0.0) return; // The pack keeps native depth authoritative.
        float ndc = mix(scene * 2.0 - 1.0, scene, Settings.y);
        limit = (ndc * originClip.w - originClip.z) / (dirClip.z - ndc * dirClip.w);
        if (first >= limit) return;
    }

    Cursor c = Cursor(ivec3(0), 0.0, 0);
    uint id = 0u;
    for (int i = 0; i < Camera.w; i++) {
        int source = ray.dir.y < 0.0 ? Camera.w - 1 - i : i;
#ifndef LOD_ENTRY
        if (entry.z != 0u && source != sourceOf(entry)) continue;
#endif
        selectSource(source);
        vec3 dir = ray.dir;
        float enter = first;
        float end = min(Eye.w, limit);
        if (abs(dir.y) < 1e-8) {
            if (rayOrigin.y < 0.0 || rayOrigin.y >= Grid.z) continue;
        } else {
            vec2 planes = (vec2(0.0, Grid.z) - rayOrigin.y) / dir.y;
            enter = max(enter, min(planes.x, planes.y));
            end = min(end, max(planes.x, planes.y));
        }
        if (enter >= end) continue;
        c = beginInterval(ray, enter);
        currentLevel = -1;
#ifndef LOD_ENTRY
        if (entry.z != 0u) {
            c = unpackHit(entry);
            currentLevel = incomingLevel;
            entry.z = 0u;
        }
#endif
        id = trace(ray, end, c);
        if (id != 0u) break;
#ifdef LOD_INTERVAL
        if (multiple || (Sampling.w == 0.0 && waterEnd - waterStart > 66.0)) break;
#elif defined(LOD_COMPLEX)
        if (front.a >= 0.996 || waterEnd - waterStart > 66.0) break;
#endif
    }

#ifdef LOD_ENTRY
    if (id == 0u) return;
    uvec4 hit = packHit(c, id);
    if ((geometryInfo(id) & (WATER | LAVA)) != 0u) hit.z |= WET;
    hits[index] = hit;
#elif defined(LOD_INTERVAL)
    // Only rays with separated water intervals or lava need full compositing.
    if (multiple || (Sampling.w == 0.0 && (geometryInfo(id) & LAVA) != 0u)) {
        hits[index].z |= COMPLEX;
        return;
    }
    uvec4 hit = id == 0u ? uvec4(0u) : packHit(c, id);
    if (waterEnd >= 0.0) {
        waterHit.z |= packHalf2x16(vec2(0.0, waterEnd - waterStart));
        if (Sampling.w == 0.0) {
            hits[waterIndex(index)] = waterHit;
        } else {
            for (int i = 0; i < 4; ++i) tintOrWater[4 * index + i] = waterHit[i];
        }
        hit.z |= WET;
        if (id == 0u) hit.z |= NO_BOTTOM;
    }
    hits[index] = hit;
#else
    finishWater();
    storeFluid(index, ray, front, surfaceDepth, id, c);
#endif
}
