package com.mirrorlink.clean.data.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "probe_macros")
public class ProbeMacroEntity {
    @PrimaryKey(autoGenerate = true)
    public long id;

    @NonNull
    public String name;
    @NonNull
    public String fourCc;
    public int subtype;
    @NonNull
    public String payloadText;
    public boolean isHex;
    public long createdAtEpochMs;

    public ProbeMacroEntity(
            @NonNull String name,
            @NonNull String fourCc,
            int subtype,
            @NonNull String payloadText,
            boolean isHex,
            long createdAtEpochMs) {
        this.name = name;
        this.fourCc = fourCc;
        this.subtype = subtype;
        this.payloadText = payloadText;
        this.isHex = isHex;
        this.createdAtEpochMs = createdAtEpochMs;
    }
}
