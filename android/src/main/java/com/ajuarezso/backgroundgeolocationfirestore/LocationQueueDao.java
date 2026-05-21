package com.ajuarezso.backgroundgeolocationfirestore;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * DAO con SQLiteOpenHelper para colear writes de ubicacion que fallaron al
 * llegar a Firestore (o que ocurrieron offline). Funciona como red de
 * seguridad encima de la persistencia local del SDK de Firestore:
 *
 *  - El SDK ya buffer-ea writes offline, pero ese buffer puede perderse si
 *    el proceso de la app se mata durante la ventana offline.
 *  - Este DAO escribe en SQLite local apenas falla un write, asi sobrevive
 *    a kills del proceso, reboots y crashes nativos.
 *
 * Diseño thread-safe:
 *  - SQLiteOpenHelper es thread-safe para reads concurrentes y serializa
 *    writes internamente, pero los metodos publicos del DAO se marcan
 *    `synchronized` para emparejar el patron del FirestoreWriter.
 *  - El Context se inyecta una sola vez desde el Service (onCreate) via
 *    `init(Context)` para evitar leak del Activity context.
 */
public class LocationQueueDao extends SQLiteOpenHelper {
    private static final String TAG = "LocationQueueDao";
    private static final String DB_NAME = "bg_geo_firestore_queue.db";
    private static final int DB_VERSION = 1;

    private static final String TABLE = "location_queue";
    private static final String COL_ID = "id";
    private static final String COL_DOC_PATH = "doc_path";
    private static final String COL_FIELD = "field";
    private static final String COL_LAT = "lat";
    private static final String COL_LNG = "lng";
    private static final String COL_ACCURACY = "accuracy";
    private static final String COL_CLIENT_TS = "client_timestamp";
    private static final String COL_ATTEMPTS = "attempts";

    /**
     * Singleton estatico — el Service lo inicializa una sola vez en onCreate
     * con el ApplicationContext (no el del Activity). El FirestoreWriter
     * lo obtiene via {@link #getInstance()} sin depender directamente de
     * Android Context.
     */
    private static @Nullable LocationQueueDao instance;

    /**
     * POJO con los campos de una fila coleada. Se devuelve desde
     * {@link #peekBatch(int)} para que el FirestoreWriter pueda re-emitir
     * los writes sin acoplarse al Cursor.
     */
    public static class QueuedLocation {
        public final long id;
        public final @NonNull String docPath;
        public final @NonNull String field;
        public final double lat;
        public final double lng;
        public final double accuracy;
        public final long clientTimestamp;
        public final int attempts;

        QueuedLocation(
            long id,
            @NonNull String docPath,
            @NonNull String field,
            double lat,
            double lng,
            double accuracy,
            long clientTimestamp,
            int attempts
        ) {
            this.id = id;
            this.docPath = docPath;
            this.field = field;
            this.lat = lat;
            this.lng = lng;
            this.accuracy = accuracy;
            this.clientTimestamp = clientTimestamp;
            this.attempts = attempts;
        }
    }

    private LocationQueueDao(@NonNull Context ctx) {
        super(ctx.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    /**
     * Inicializa el singleton con el ApplicationContext. Idempotente — llamar
     * mas de una vez no rompe nada (solo se construye una instancia).
     *
     * Debe llamarse desde {@link BackgroundGeolocationFirestoreService#onCreate()}
     * antes de que el FirestoreWriter intente enqueue-ar nada.
     */
    public static synchronized void init(@NonNull Context ctx) {
        if (instance == null) {
            instance = new LocationQueueDao(ctx);
            Log.i(TAG, "DAO initialized with " + DB_NAME);
        }
    }

    /**
     * Devuelve la instancia ya inicializada, o null si init() no se llamo
     * todavia. El FirestoreWriter debe degradar grace-fully cuando es null
     * (offline-queue desactivada) para no crashear en tests que no levantan
     * el Service.
     */
    @Nullable
    public static synchronized LocationQueueDao getInstance() {
        return instance;
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(
            "CREATE TABLE " + TABLE + " (" +
                COL_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, " +
                COL_DOC_PATH + " TEXT NOT NULL, " +
                COL_FIELD + " TEXT NOT NULL, " +
                COL_LAT + " REAL NOT NULL, " +
                COL_LNG + " REAL NOT NULL, " +
                COL_ACCURACY + " REAL, " +
                COL_CLIENT_TS + " INTEGER NOT NULL, " +
                COL_ATTEMPTS + " INTEGER DEFAULT 0" +
                ")"
        );
        db.execSQL("CREATE INDEX idx_client_ts ON " + TABLE + "(" + COL_CLIENT_TS + ")");
        Log.i(TAG, "schema created v" + DB_VERSION);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // v1 — no migraciones aun. Cuando agreguemos columnas, mantener data
        // existente con ALTER TABLE; nunca DROP en silencio (perderia writes
        // coleados que el user aun no recupero).
        Log.w(TAG, "onUpgrade " + oldVersion + " → " + newVersion + " — no-op");
    }

    /**
     * Inserta una fila nueva con los datos del write fallado. `attempts`
     * arranca en 0 y se incrementa con {@link #incrementAttempts(Collection)}
     * cada vez que se reintenta sin exito.
     *
     * @return rowId insertado, o -1 si fallo el INSERT
     */
    public synchronized long enqueue(
        @NonNull String docPath,
        @NonNull String field,
        double lat,
        double lng,
        double accuracy
    ) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues cv = new ContentValues();
            cv.put(COL_DOC_PATH, docPath);
            cv.put(COL_FIELD, field);
            cv.put(COL_LAT, lat);
            cv.put(COL_LNG, lng);
            cv.put(COL_ACCURACY, accuracy);
            cv.put(COL_CLIENT_TS, System.currentTimeMillis());
            long rowId = db.insert(TABLE, null, cv);
            Log.d(TAG, "enqueued rowId=" + rowId + " path=" + docPath);
            return rowId;
        } catch (Exception e) {
            Log.e(TAG, "enqueue failed: " + e.getMessage(), e);
            return -1;
        }
    }

    /**
     * Lee un batch ordenado por client_timestamp ASC (oldest first) — asi el
     * flush respeta el orden FIFO del coleado. NO marca las filas como
     * "in-flight": esa logica vive en el FirestoreWriter, que elimina con
     * {@link #delete(Collection)} solo despues de que el write a Firestore
     * confirme exito.
     */
    @NonNull
    public synchronized List<QueuedLocation> peekBatch(int limit) {
        List<QueuedLocation> out = new ArrayList<>();
        if (limit <= 0) return out;
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor c = db.query(
                TABLE,
                new String[]{COL_ID, COL_DOC_PATH, COL_FIELD, COL_LAT, COL_LNG, COL_ACCURACY, COL_CLIENT_TS, COL_ATTEMPTS},
                null,
                null,
                null,
                null,
                COL_CLIENT_TS + " ASC",
                String.valueOf(limit)
            );
            try {
                while (c.moveToNext()) {
                    out.add(new QueuedLocation(
                        c.getLong(0),
                        c.getString(1),
                        c.getString(2),
                        c.getDouble(3),
                        c.getDouble(4),
                        c.isNull(5) ? 0.0 : c.getDouble(5),
                        c.getLong(6),
                        c.getInt(7)
                    ));
                }
            } finally {
                c.close();
            }
        } catch (Exception e) {
            Log.e(TAG, "peekBatch failed: " + e.getMessage(), e);
        }
        return out;
    }

    /**
     * Borra las filas cuyos ids esten en la coleccion. Se llama despues de
     * que Firestore confirma el flush.
     */
    public synchronized int delete(@NonNull Collection<Long> ids) {
        if (ids.isEmpty()) return 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            String inClause = buildInClause(ids);
            int removed = db.delete(TABLE, COL_ID + " IN (" + inClause + ")", null);
            Log.d(TAG, "deleted " + removed + " rows");
            return removed;
        } catch (Exception e) {
            Log.e(TAG, "delete failed: " + e.getMessage(), e);
            return 0;
        }
    }

    /**
     * Incrementa `attempts` para las filas dadas. Se usa para trackear
     * cuantos reintentos lleva una fila antes de descartarla (politica de
     * dead-letter, opcional).
     */
    public synchronized int incrementAttempts(@NonNull Collection<Long> ids) {
        if (ids.isEmpty()) return 0;
        try {
            SQLiteDatabase db = getWritableDatabase();
            String inClause = buildInClause(ids);
            // execSQL no devuelve rowsAffected — usamos rawQuery con changes()
            // o un UPDATE directo. Para simpleza, UPDATE + queryAffected.
            db.execSQL(
                "UPDATE " + TABLE + " SET " + COL_ATTEMPTS + " = " + COL_ATTEMPTS + " + 1 " +
                "WHERE " + COL_ID + " IN (" + inClause + ")"
            );
            return ids.size();
        } catch (Exception e) {
            Log.e(TAG, "incrementAttempts failed: " + e.getMessage(), e);
            return 0;
        }
    }

    /**
     * Borra filas mas viejas que `maxAgeMillis` (medido contra
     * `client_timestamp`). Util para evitar que la queue crezca infinito
     * cuando el device queda offline por dias y al volver no tiene sentido
     * empujar ubicaciones viejas (driver ya no esta en esa ruta).
     */
    public synchronized int pruneOld(long maxAgeMillis) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            long cutoff = System.currentTimeMillis() - maxAgeMillis;
            int removed = db.delete(TABLE, COL_CLIENT_TS + " < ?", new String[]{String.valueOf(cutoff)});
            if (removed > 0) {
                Log.i(TAG, "pruned " + removed + " rows older than " + maxAgeMillis + "ms");
            }
            return removed;
        } catch (Exception e) {
            Log.e(TAG, "pruneOld failed: " + e.getMessage(), e);
            return 0;
        }
    }

    /**
     * Helper estatico para tests / debugging — devuelve cuantas filas hay
     * actualmente coleadas. NO usar en hot-path (hace COUNT(*) full scan).
     */
    public synchronized long count() {
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + TABLE, null);
            try {
                return c.moveToFirst() ? c.getLong(0) : 0L;
            } finally {
                c.close();
            }
        } catch (Exception e) {
            Log.e(TAG, "count failed: " + e.getMessage(), e);
            return 0L;
        }
    }

    private static String buildInClause(@NonNull Collection<Long> ids) {
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (Long id : ids) {
            if (!first) sb.append(",");
            sb.append(id);
            first = false;
        }
        return sb.toString();
    }
}
