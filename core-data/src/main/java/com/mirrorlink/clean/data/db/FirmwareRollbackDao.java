package com.mirrorlink.clean.data.db;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface FirmwareRollbackDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void upsert(FirmwareRollbackEntity entity);

    @Query("SELECT * FROM firmware_rollback ORDER BY updatedAtEpochMs DESC")
    List<FirmwareRollbackEntity> getAllOrdered();

    @Query("SELECT * FROM firmware_rollback WHERE vidVer = :vid AND pidVer = :pid AND status IN ('DOWNLOADED', 'INSTALLED') ORDER BY updatedAtEpochMs DESC")
    List<FirmwareRollbackEntity> getVerifiedBackupsForTarget(int vid, int pid);

    @Query("SELECT * FROM firmware_rollback WHERE status = 'QUARANTINED'")
    List<FirmwareRollbackEntity> getQuarantined();
}
