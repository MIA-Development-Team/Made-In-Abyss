package com.altnoir.mementoinabyss.impl.whistle.skill;

import lombok.Getter;
import lombok.experimental.Accessors;

public enum WhistleNote {
    UP("\u2191"),
    DOWN("\u2193"),
    LEFT("\u2190"),
    RIGHT("\u2192");

    @Getter
    @Accessors(fluent = true)
    private final String symbol;

    WhistleNote(String symbol) {
        this.symbol = symbol;
    }
}
