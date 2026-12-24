package com.dilekci.scanner.ai.pro;

import android.content.Context;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;

/** Private, durable scan queue. All writes should run on the scan worker. */
public final class ScanStore extends SQLiteOpenHelper {
    public ScanStore(Context context) {
        super(context.getApplicationContext(), "scan_progress_v7.db", null, 2);
        // Keep the same database and schema; WAL lets readers coexist with the scan writer.
        setWriteAheadLoggingEnabled(true);
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE job (id INTEGER PRIMARY KEY, total INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, exported INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE queue (id INTEGER PRIMARY KEY, url TEXT NOT NULL UNIQUE, name TEXT NOT NULL, result TEXT, width INTEGER, height INTEGER)");
        db.execSQL("CREATE INDEX queue_pending_idx ON queue(result, id)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion == 1 && newVersion == 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS queue_pending_idx ON queue(result, id)");
            return;
        }
        throw new IllegalStateException("Unsupported scan database migration");
    }
    public boolean hasPending() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM job WHERE exported=0 LIMIT 1", null)) {
            return c.moveToFirst();
        }
    }
    /** Call only after explicit approval to replace an unfinished job. */
    public int replaceQueue(java.io.File source) throws java.io.IOException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            db.delete("queue", null, null);
            db.delete("job", null, null);
            int count = 0;
            String name = "Kanal";
            try (SQLiteStatement insert = db.compileStatement("INSERT OR IGNORE INTO queue(url,name) VALUES (?,?)");
                 java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(source), java.nio.charset.StandardCharsets.UTF_8), 32768)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.replace("\uFEFF", "").trim();
                    if (line.startsWith("#EXTINF")) {
                        int comma = line.indexOf(',');
                        name = comma < 0 ? "Kanal" : line.substring(comma + 1).trim();
                    } else if (line.startsWith("https://") || line.startsWith("http://")) {
                        insert.bindString(1, line);
                        insert.bindString(2, name.isEmpty() ? "Kanal" : name);
                        if (insert.executeInsert() != -1) {
                            if (++count > 50000) throw new java.io.IOException("En fazla 50.000 kanal");
                        }
                        name = "Kanal";
                    }
                }
            }
            if (count == 0) throw new java.io.IOException("Geçerli kanal yok");
            ContentValues job = new ContentValues(); job.put("id", 1); job.put("total", count);
            db.insertOrThrow("job", null, job);
            db.setTransactionSuccessful();
            return count;
        } finally { db.endTransaction(); }
    }
    /** Add unique URLs to the current unfinished job, without touching results.
     * Returns -1 if the batch would exceed the existing 50,000-channel limit. */
    public int appendQueue(java.io.File source) throws java.io.IOException {
        SQLiteDatabase db=getWritableDatabase();db.beginTransactionNonExclusive();
        try{
            int total;
            try(Cursor cursor=db.rawQuery("SELECT total FROM job WHERE id=1 AND exported=0",null)){
                if(!cursor.moveToFirst())throw new java.io.IOException("Aktif tarama yok");
                total=cursor.getInt(0);
            }
            int added=0;String name="Kanal";
            try(SQLiteStatement insert=db.compileStatement("INSERT OR IGNORE INTO queue(url,name) VALUES (?,?)");
                java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(source),java.nio.charset.StandardCharsets.UTF_8),32768)){
                String line;
                while((line=reader.readLine())!=null){
                    line=line.replace("\uFEFF","").trim();
                    if(line.startsWith("#EXTINF")){int comma=line.indexOf(',');name=comma<0?"Kanal":line.substring(comma+1).trim();}
                    else if(line.startsWith("https://")||line.startsWith("http://")){
                        insert.bindString(1,line);insert.bindString(2,name.isEmpty()?"Kanal":name);
                        if(insert.executeInsert()!=-1&&total+(++added)>50000)return -1;
                        name="Kanal";
                    }
                }
            }
            db.execSQL("UPDATE job SET total=total+? WHERE id=1",new Object[]{added});
            db.setTransactionSuccessful();return added;
        }finally{db.endTransaction();}
    }
    public Cursor allChannels(){return getReadableDatabase().rawQuery("SELECT url,name FROM queue ORDER BY id",null);}
    public Cursor nextChannel() {
        return getReadableDatabase().rawQuery("SELECT id,url,name FROM queue WHERE result IS NULL ORDER BY id LIMIT 1", null);
    }
    public void complete(long id, String result, int width, int height) {
        if (result == null || result.startsWith("SYSTEM")) throw new IllegalArgumentException("Invalid channel result");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            ContentValues v = new ContentValues(); v.put("result", result); v.put("width", width); v.put("height", height);
            if (db.update("queue", v, "id=? AND result IS NULL", new String[]{Long.toString(id)}) != 1) throw new IllegalStateException("Channel already completed or missing");
            db.execSQL("UPDATE job SET done=done+1 WHERE id=1");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    public Cursor progress() { return getReadableDatabase().rawQuery("SELECT total,done,exported FROM job WHERE id=1", null); }
    public Cursor results() { return getReadableDatabase().rawQuery("SELECT id,url,name,result,width,height FROM queue WHERE result IS NOT NULL ORDER BY id", null); }
    public void markExported() {
        ContentValues v = new ContentValues(); v.put("exported", 1);
        if (getWritableDatabase().update("job", v, "id=1 AND done=total", null) != 1) throw new IllegalStateException("Scan incomplete");
    }
}
