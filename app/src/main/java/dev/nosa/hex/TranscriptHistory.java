package dev.nosa.hex;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;

/** Phone-private history; deliberately excluded from backup along with the rest of Hex. */
final class TranscriptHistory extends SQLiteOpenHelper {
  record Entry(
      long id,
      long createdAt,
      String text,
      String original,
      String mode,
      String engine,
      String error) {}

  TranscriptHistory(Context context) {
    this(context, "transcript-history.db");
  }

  TranscriptHistory(Context context, String databaseName) {
    super(context.getApplicationContext(), databaseName, null, 2);
  }

  @Override
  public void onCreate(SQLiteDatabase db) {
    db.execSQL("CREATE TABLE transcripts (id INTEGER PRIMARY KEY AUTOINCREMENT, created_at INTEGER NOT NULL,"
        + " text TEXT NOT NULL, original TEXT NOT NULL, mode TEXT NOT NULL, engine TEXT NOT NULL,"
        + " error TEXT NOT NULL DEFAULT '')");
  }

  @Override
  public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    if (oldVersion < 2) {
      db.execSQL("ALTER TABLE transcripts ADD COLUMN error TEXT NOT NULL DEFAULT ''");
    }
  }

  void add(String text, String original, String mode, String engine) {
    add(text, original, mode, engine, "");
  }

  long add(String text, String original, String mode, String engine, String error) {
    if (original == null || original.isBlank()) return -1;
    ContentValues values = new ContentValues();
    values.put("created_at", System.currentTimeMillis());
    values.put("text", text);
    values.put("original", original);
    values.put("mode", mode);
    values.put("engine", engine);
    values.put("error", error == null ? "" : error);
    return getWritableDatabase().insertOrThrow("transcripts", null, values);
  }

  void update(long id, String text, String mode, String error) {
    if (id < 0) return;
    ContentValues values = new ContentValues();
    values.put("text", text);
    values.put("mode", mode);
    values.put("error", error == null ? "" : error);
    getWritableDatabase().update("transcripts", values, "id = ?", new String[] {Long.toString(id)});
  }

  List<Entry> search(String query, int limit) {
    List<Entry> entries = new ArrayList<>();
    String pattern = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    try (Cursor cursor = getReadableDatabase().query("transcripts", null,
        "(text LIKE ? ESCAPE '\\' OR original LIKE ? ESCAPE '\\')", new String[] {pattern, pattern},
        null, null, "created_at DESC, id DESC", Integer.toString(limit))) {
      while (cursor.moveToNext()) {
        String err = cursor.getColumnCount() > 6 && !cursor.isNull(6) ? cursor.getString(6) : "";
        entries.add(new Entry(cursor.getLong(0), cursor.getLong(1), cursor.getString(2),
            cursor.getString(3), cursor.getString(4), cursor.getString(5), err));
      }
    }
    return entries;
  }

  void delete(long id) {
    getWritableDatabase().delete("transcripts", "id = ?", new String[] {Long.toString(id)});
  }

  void clear() {
    getWritableDatabase().delete("transcripts", null, null);
  }
}
