package com.mirrorlink.clean.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface DeviceHistoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void upsert(DeviceHistoryEntity entity);

    @Query("SELECT * FROM device_history ORDER BY lastSeenEpochMs DESC")
    List<DeviceHistoryEntity> getAllOrdered();
}
