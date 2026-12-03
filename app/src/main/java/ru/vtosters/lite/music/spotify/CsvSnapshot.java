// SPDX-License-Identifier: MIT
package ru.vtosters.lite.music.spotify;

import java.util.Collections;
import java.util.List;

/** IMP-4: immutable description of one CSV import (hash, order, warnings, partial flag). */
public final class CsvSnapshot {
    public final String name;
    public final String fileHash;
    public final int rowCount;
    public final List<String> order;
    public final List<String> warnings;
    public final boolean partial;
    public final int duplicates;
    public final int episodes;
    public final int localFiles;
    public final int invalid;

    CsvSnapshot(String name, String fileHash, int rowCount, List<String> order,
                List<String> warnings, boolean partial, int duplicates, int episodes,
                int localFiles, int invalid) {
        this.name = name == null ? "" : name;
        this.fileHash = fileHash == null ? "" : fileHash;
        this.rowCount = rowCount;
        this.order = Collections.unmodifiableList(order);
        this.warnings = Collections.unmodifiableList(warnings);
        this.partial = partial;
        this.duplicates = duplicates;
        this.episodes = episodes;
        this.localFiles = localFiles;
        this.invalid = invalid;
    }

    public boolean hasWarnings() {
        return !warnings.isEmpty() || duplicates > 0 || episodes > 0
                || localFiles > 0 || invalid > 0;
    }

    public String summary() {
        StringBuilder text = new StringBuilder();
        text.append(rowCount).append(" строк");
        if (duplicates > 0) text.append(", дублей ").append(duplicates);
        if (episodes > 0) text.append(", эпизодов ").append(episodes);
        if (localFiles > 0) text.append(", локальных ").append(localFiles);
        if (invalid > 0) text.append(", пропущено ").append(invalid);
        if (partial) text.append(", файл неполный");
        return text.toString();
    }
}
