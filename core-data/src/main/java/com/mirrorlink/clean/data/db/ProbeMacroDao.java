package com.mirrorlink.clean.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.Query;

import java.util.List;

@Dao
public interface ProbeMacroDao {
    @Insert
    long insert(ProbeMacroEntity entity);

    @Query("SELECT * FROM probe_macros ORDER BY createdAtEpochMs ASC")
    List<ProbeMacroEntity> getAll();

    @Query("DELETE FROM probe_macros WHERE id = :id")
    void deleteById(long id);

    @Query("SELECT COUNT(*) FROM probe_macros")
    int count();
}
