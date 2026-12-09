package com.mirrorlink.clean.data.db;

import android.content.Context;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

@Database(
        entities = {
                DeviceHistoryEntity.class,
                FirmwareRollbackEntity.class,
                OtaAuditEntity.class,
                ProbeMacroEntity.class
        },
        version = 1,
        exportSchema = false
)
public abstract class MirrorLinkDatabase extends RoomDatabase {
    public abstract DeviceHistoryDao deviceHistoryDao();
    public abstract FirmwareRollbackDao firmwareRollbackDao();
    public abstract OtaAuditDao otaAuditDao();
    public abstract ProbeMacroDao probeMacroDao();

    private static volatile MirrorLinkDatabase INSTANCE;

    public static MirrorLinkDatabase getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (MirrorLinkDatabase.class) {
                if (INSTANCE == null) {
                    INSTANCE = Room.databaseBuilder(
                            context.getApplicationContext(),
                            MirrorLinkDatabase.class,
                            "mirrorlink_clean.db"
                    ).build();
                }
            }
        }
        return INSTANCE;
    }
}
