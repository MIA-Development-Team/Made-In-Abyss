package com.altnoir.mementoinabyss.compat.iris;

import static org.lwjgl.opengl.GL43C.*;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.compat.MiaMods;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import com.mojang.blaze3d.opengl.GlTexture;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.function.Function;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.blending.BlendModeFunction;
import net.irisshaders.iris.gl.program.ComputeProgram;
import net.irisshaders.iris.gl.program.Program;
import net.irisshaders.iris.gl.program.ProgramBuilder;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.state.FogMode;
import net.irisshaders.iris.gl.state.ValueUpdateNotifier;
import net.irisshaders.iris.gl.uniform.DynamicLocationalUniformHolder;
import net.irisshaders.iris.gl.uniform.LocationalUniformHolder;
import net.irisshaders.iris.gl.uniform.Uniform;
import net.irisshaders.iris.gl.uniform.UniformHolder;
import net.irisshaders.iris.gl.uniform.UniformType;
import net.irisshaders.iris.gl.uniform.UniformUpdateFrequency;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.samplers.IrisSamplers;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.custom.CustomUniforms;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

/**
 * Voxy v1 programs after Iris has expanded the active dimension, profile and includes.
 * See <a href="https://github.com/MCRcortex/voxy/blob/c47fc18e04be0563e66a675fcbbf2953db6a4b08/src/main/java/me/cortex/voxy/client/iris/IrisShaderPatch.java">IrisShaderPatch</a>.
 */
public record IrisLodShader(
        int[] opaqueDrawBuffers,
        int[] translucentDrawBuffers,
        List<String> uniforms,
        Map<String, String> samplers,
        Map<Integer, String> ssbos,
        List<Blend> blending,
        String solidPatch,
        @Nullable String waterPatch,
        @Nullable String taaOffset,
        boolean excludeLodsFromVanillaDepth,
        boolean useViewportDims,
        float scaleX,
        float scaleY) {
    public static final String CONFIG = "voxy.json";
    public static final String OPAQUE = "voxy_opaque.glsl";
    public static final String WATER = "voxy_translucent.glsl";
    public static final String TAA = "voxy_taa.glsl";
    private static final Gson JSON = new GsonBuilder().setStrictness(Strictness.LENIENT).create();

    public interface Pack {
        boolean mia$lodChanged();

        boolean mia$lodEnabled();
    }

    public interface Source {
        @Nullable IrisLodShader mia$lodShader();
    }

    record Blend(int index, BlendMode mode) {}

    private record Config(
            int version,
            int @Nullable [] opaqueDrawBuffers,
            int @Nullable [] translucentDrawBuffers,
            @Nullable List<String> uniforms,
            @Nullable JsonElement samplers,
            @Nullable JsonElement blending,
            boolean excludeLodsFromVanillaDepth,
            @Nullable String taaOffset,
            @Nullable String opaquePatchData,
            @Nullable String translucentPatchData,
            float @Nullable [] renderScale,
            boolean useViewportDims,
            @Nullable Map<Integer, String> ssbos) {}

    // The macro must be present while parsing shaders.properties, before ProgramSet exists.
    // A raw voxy.json can itself be just an #include or depend on the pack's current options.
    public static boolean supports(Path root) {
        if (MiaMods.VOXY.isLoaded() || MiaMods.DISTANTHORIZONS.isLoaded()) return false;
        if (Files.isRegularFile(root.resolve(CONFIG))) return true;
        // Pack-defined dimension directories may be nested. Without dimension.properties
        // Iris only looks in the three vanilla world directories.
        if (!Files.isRegularFile(root.resolve("dimension.properties"))) {
            return Files.isRegularFile(root.resolve("world0/" + CONFIG))
                    || Files.isRegularFile(root.resolve("world-1/" + CONFIG))
                    || Files.isRegularFile(root.resolve("world1/" + CONFIG));
        }
        try (var entries =
                Files.find(
                        root,
                        Integer.MAX_VALUE,
                        (path, attributes) ->
                                attributes.isRegularFile() && path.endsWith(CONFIG))) {
            return entries.findAny().isPresent();
        } catch (IOException | UncheckedIOException failure) {
            MementoInAbyss.LOGGER.warn("Cannot locate LOD shader programs", failure);
            return false;
        }
    }

    public static @Nullable IrisLodShader read(Function<String, @Nullable String> source) {
        try {
            String json = source.apply(CONFIG);
            if (json == null || json.isBlank()) return null;
            Config config = parseConfig(json);
            if (config.version != 1)
                throw new IllegalArgumentException(
                        "Unsupported voxy.json version " + config.version);
            String solid = patch(source, OPAQUE, config.opaquePatchData);
            String water = patch(source, WATER, config.translucentPatchData);
            if (solid == null
                    || config.opaqueDrawBuffers == null
                    || config.translucentDrawBuffers == null
                    || config.uniforms == null)
                throw new IllegalArgumentException(
                        "voxy.json requires an opaque patch, uniforms and both draw buffer lists");
            float[] scale = config.renderScale;
            float sx = scale == null || scale.length == 0 ? 1 : scale[0];
            float sy = scale == null || scale.length < 2 ? sx : scale[1];
            if ((scale != null && scale.length > 2) || !(sx > 0 && sx <= 1 && sy > 0 && sy <= 1))
                throw new IllegalArgumentException("Invalid LOD renderScale");
            return new IrisLodShader(
                    config.opaqueDrawBuffers,
                    config.translucentDrawBuffers,
                    config.uniforms.stream().distinct().toList(),
                    samplers(config.samplers),
                    config.ssbos == null ? Map.of() : config.ssbos,
                    blending(config.blending, config.translucentDrawBuffers.length),
                    solid,
                    water,
                    patch(source, TAA, config.taaOffset),
                    config.excludeLodsFromVanillaDepth,
                    config.useViewportDims,
                    sx,
                    sy);
        } catch (RuntimeException failure) {
            MementoInAbyss.LOGGER.warn("Cannot read dimension LOD shaders", failure);
            return null;
        }
    }

    private static @Nullable String patch(
            Function<String, @Nullable String> source, String file, @Nullable String inline) {
        String external = source.apply(file);
        String result = external == null ? inline : external;
        return result == null || result.isBlank() ? null : result;
    }

    // Voxy allows settings.glsl inside a multiline JSON string, including GLSL comments.
    private static Config parseConfig(String source) {
        source = source.replace("void _cfi_ignoreMarker() {}", "");
        try {
            return JSON.fromJson(source, Config.class);
        } catch (JsonSyntaxException ignored) {
            // Included settings can contain unescaped comments inside a JSON string.
        }
        var result = new StringBuilder(source.length() + 16);
        for (String line : source.replace("\\", "\\\\").split("\n")) {
            int comment = line.indexOf("//");
            if (comment < 0) result.append(line);
            else
                result.append(line, 0, comment)
                        .append(line.substring(comment).replace("\"", "\\\""));
            result.append('\n');
        }
        return JSON.fromJson(result.toString(), Config.class);
    }

    private static Map<String, String> samplers(@Nullable JsonElement value) {
        var types = new LinkedHashMap<String, String>();
        if (value == null) return types;
        if (value.isJsonArray()) {
            for (var sampler : value.getAsJsonArray())
                types.put(sampler.getAsString(), samplerType(sampler.getAsString()));
        } else {
            value.getAsJsonObject()
                    .asMap()
                    .forEach(
                            (name, type) ->
                                    types.put(
                                            name,
                                            type.isJsonNull()
                                                    ? samplerType(name)
                                                    : type.getAsString()));
        }
        return types;
    }

    private static String samplerType(String name) {
        return name.startsWith("shadowtex") ? "sampler2DShadow" : "sampler2D";
    }

    private static List<Blend> blending(@Nullable JsonElement value, int size) {
        if (value == null || value.isJsonPrimitive() && value.getAsString().equalsIgnoreCase("off"))
            return List.of();
        var modes = new ArrayList<Blend>();
        var entries = value.getAsJsonObject();
        for (var key : entries.keySet()) {
            int index = Integer.parseInt(key);
            if (index < -1 || index >= size)
                throw new IllegalArgumentException("Invalid LOD blend index " + index);
        }
        for (int i = 0; i < size; i++) {
            var entry = entries.get(Integer.toString(i));
            if (entry == null) entry = entries.get("-1");
            if (entry == null
                    || entry.isJsonPrimitive() && entry.getAsString().equalsIgnoreCase("off"))
                continue;
            String[] args =
                    entry.isJsonArray()
                            ? entry.getAsJsonArray().asList().stream()
                                    .map(JsonElement::getAsString)
                                    .toArray(String[]::new)
                            : entry.getAsString().trim().split("\\s+");
            if (args.length != 4)
                throw new IllegalArgumentException("Invalid LOD blend mode " + entry);
            modes.add(
                    new Blend(
                            i,
                            new BlendMode(
                                    factor(args[0]),
                                    factor(args[1]),
                                    factor(args[2]),
                                    factor(args[3]))));
        }
        return modes;
    }

    private static int factor(String token) {
        String name = token.toUpperCase(Locale.ROOT).replaceFirst("^GL_", "");
        return switch (name) {
            case "SRC1_COLOR" -> GL_SRC1_COLOR;
            case "ONE_MINUS_SRC1_COLOR" -> GL_ONE_MINUS_SRC1_COLOR;
            case "SRC1_ALPHA" -> GL_SRC1_ALPHA;
            case "ONE_MINUS_SRC1_ALPHA" -> GL_ONE_MINUS_SRC1_ALPHA;
            default -> BlendModeFunction.valueOf(name).getGlId();
        };
    }

    private static final String VERTEX =
            """
            #version 430 core
            void main() {
                vec2 corner = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
                gl_Position = vec4(corner * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    // Ask Iris for the types of both custom and dynamic uniforms instead of maintaining
    // a second name/type table. Only the linked programs actually request locations.
    private static final class Types implements DynamicLocationalUniformHolder {
        final Map<String, UniformType> types = new HashMap<>();

        @Override
        public OptionalInt location(String name, UniformType type) {
            types.put(name, type);
            return OptionalInt.empty();
        }

        @Override
        public DynamicLocationalUniformHolder addDynamicUniform(
                Uniform uniform, ValueUpdateNotifier notifier) {
            return this;
        }

        @Override
        public LocationalUniformHolder addUniform(
                UniformUpdateFrequency frequency, Uniform uniform) {
            return this;
        }

        @Override
        public UniformHolder externallyManagedUniform(String name, UniformType type) {
            return this;
        }
    }

    String declarations(CustomUniforms custom) {
        var holder = new Types();
        CommonUniforms.addDynamicUniforms(holder, FogMode.PER_FRAGMENT);
        custom.assignTo(holder);
        var source = new StringBuilder("#version 430 core\n");
        for (String name : uniforms) {
            UniformType type = holder.types.get(name);
            if (type == null) {
                MementoInAbyss.LOGGER.warn("Unknown Iris uniform in voxy.json: {}", name);
                continue;
            }
            String glsl =
                    switch (type) {
                        case VEC2I -> "ivec2";
                        case VEC3I -> "ivec3";
                        case VEC4I -> "ivec4";
                        default -> type.name().toLowerCase(Locale.ROOT);
                    };
            source.append("uniform ").append(glsl).append(' ').append(name).append(";\n");
        }
        return source.toString();
    }

    private static void bindUniforms(ProgramBuilder builder, CustomUniforms custom) {
        CommonUniforms.addDynamicUniforms(builder, FogMode.PER_FRAGMENT);
        custom.assignTo(builder);
    }

    static Program compileDepth(IrisLodPipeline pipeline, CustomUniforms custom) {
        var builder =
                ProgramBuilder.begin(
                        "mia_lod_depth",
                        VERTEX,
                        null,
                        """
                        #version 430 core
                        uniform sampler2D vxDepthTexTrans;
                        uniform mat4 vxProjInv, gbufferProjection;
                        void main() {
                            float z = texelFetch(vxDepthTexTrans, ivec2(gl_FragCoord.xy), 0).r;
                            if (z <= 0.0 || z >= 1.0) discard;
                            vec2 uv = gl_FragCoord.xy / vec2(textureSize(vxDepthTexTrans, 0));
                            vec4 clip = gbufferProjection * (vxProjInv * vec4(vec3(uv, z) * 2.0 - 1.0, 1.0));
                            float ndc = clip.z / clip.w;
                            gl_FragDepth = clamp(%s, 0.0, 0.99999994);
                        }
                        """
                                .formatted(
                                        RenderSystem.getDevice().isZZeroToOne()
                                                ? "ndc"
                                                : "0.5 * ndc + 0.5"),
                        IrisSamplers.WORLD_RESERVED_TEXTURE_UNITS);
        custom.assignTo(builder);
        pipeline.addSamplers(builder);
        var program = builder.build();
        custom.mapholderToPass(builder, program);
        return program;
    }

    ComputeProgram compileOffset(CustomUniforms custom, String declarations) {
        var builder =
                ProgramBuilder.beginCompute(
                        "mia_lod_jitter",
                        declarations
                                + """
                                layout(local_size_x = 1) in;
                                layout(std430, binding = 7) writeonly buffer MiaJitter { vec2 miaOffset; };
                                vec2 miaPackOffset()
                                """
                                + taaOffset
                                + "\nvoid main() { miaOffset = miaPackOffset(); }\n",
                        IrisSamplers.WORLD_RESERVED_TEXTURE_UNITS);
        bindUniforms(builder, custom);
        var program = builder.buildCompute();
        custom.mapholderToPass(builder, program);
        return program;
    }

    Program compile(
            IrisRenderingPipeline pipeline,
            String declarations,
            String patch,
            boolean water,
            int[] bindings)
            throws IOException {
        var custom = pipeline.getCustomUniforms();
        var fragment = new StringBuilder(declarations);
        if (water) fragment.append("#define MIA_WATER\n");
        samplers.forEach(
                (name, type) ->
                        fragment.append("uniform ")
                                .append(type)
                                .append(' ')
                                .append(name)
                                .append(";\n"));
        fragment.append(ssbos.getOrDefault(-1, "")).append('\n');
        for (int i = 0; i < bindings.length; i++) {
            fragment.append("layout(binding = ")
                    .append(IrisLodPipeline.binding(i))
                    .append(") restrict buffer MiaIrisBuffer")
                    .append(i)
                    .append(ssbos.get(bindings[i]))
                    .append(";\n");
        }
        try (var in =
                Minecraft.getInstance()
                        .getResourceManager()
                        .open(MementoInAbyss.asResource("shaders/lod/emit.glsl"))) {
            fragment.append(new String(in.readAllBytes(), StandardCharsets.UTF_8)).append('\n');
        }
        // Give the pack the fragment coordinates of the actual voxel intersection.
        fragment.append(patch.replaceAll("\\bgl_FragCoord\\b", "miaHitCoord"));
        var builder =
                ProgramBuilder.begin(
                        water ? "mia_lod_water" : "mia_lod_opaque",
                        VERTEX,
                        null,
                        fragment.toString(),
                        IrisSamplers.WORLD_RESERVED_TEXTURE_UNITS);
        bindUniforms(builder, custom);
        pipeline.addGbufferOrShadowSamplers(
                builder, builder, pipeline::getFlippedAfterPrepare, false, true, true, false);
        // The preceding pass leaves the block atlas in Iris's albedo unit. It doesn't
        // bind the vanilla lightmap, so supply it explicitly when the patch samples it.
        builder.addDynamicSampler(
                () ->
                        ((GlTexture) Minecraft.getInstance().gameRenderer.levelLightmap().texture())
                                .glId(),
                GlSampler.LINEAR,
                "lightmap");
        var program = builder.build();
        custom.mapholderToPass(builder, program);
        return program;
    }
}
