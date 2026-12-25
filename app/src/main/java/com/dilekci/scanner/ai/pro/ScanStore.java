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
        super(context.getApplicationContext(), "scan_progress_v7.db", null, 6);
        // Version 6 adds nullable metadata; all existing rows remain.
        setWriteAheadLoggingEnabled(true);
    }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE job (id INTEGER PRIMARY KEY, total INTEGER NOT NULL, done INTEGER NOT NULL DEFAULT 0, exported INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE queue (id INTEGER PRIMARY KEY, url TEXT NOT NULL UNIQUE, name TEXT NOT NULL, result TEXT, width INTEGER, height INTEGER)");
        db.execSQL("CREATE INDEX queue_pending_idx ON queue(result, id)");
        createHistory(db);
        createMergeOutput(db);
        addDiagnosticColumns(db);
        addMetadataColumns(db);
    }
    private void createHistory(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS job_history (id INTEGER PRIMARY KEY, total INTEGER NOT NULL, done INTEGER NOT NULL, exported INTEGER NOT NULL, archived_at INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS queue_history (job_id INTEGER NOT NULL, channel_id INTEGER NOT NULL, url TEXT NOT NULL, name TEXT NOT NULL, result TEXT, width INTEGER, height INTEGER, PRIMARY KEY(job_id,channel_id))");
        db.execSQL("CREATE TABLE IF NOT EXISTS batch_receipts (filename TEXT PRIMARY KEY)");
    }
    private void createMergeOutput(SQLiteDatabase db){
        db.execSQL("CREATE TABLE IF NOT EXISTS merge_output (id INTEGER PRIMARY KEY, name TEXT NOT NULL, uri TEXT, published INTEGER NOT NULL DEFAULT 0)");
    }
    private void addDiagnosticColumns(SQLiteDatabase db){
        db.execSQL("ALTER TABLE queue ADD COLUMN detail TEXT");
        db.execSQL("ALTER TABLE queue_history ADD COLUMN detail TEXT");
    }
    private void addMetadataColumns(SQLiteDatabase db){
        db.execSQL("ALTER TABLE queue ADD COLUMN country TEXT");
        db.execSQL("ALTER TABLE queue ADD COLUMN category TEXT");
        db.execSQL("ALTER TABLE queue_history ADD COLUMN country TEXT");
        db.execSQL("ALTER TABLE queue_history ADD COLUMN category TEXT");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 1 || oldVersion > 5 || newVersion != 6)
            throw new IllegalStateException("Unsupported scan database migration");
        if (oldVersion == 1) db.execSQL("CREATE INDEX IF NOT EXISTS queue_pending_idx ON queue(result, id)");
        if (oldVersion < 3) createHistory(db);
        if (oldVersion < 4) createMergeOutput(db);
        if (oldVersion < 5) addDiagnosticColumns(db);
        if (oldVersion < 6) addMetadataColumns(db);
    }
    private boolean received(SQLiteDatabase db, java.io.File source) {
        try (Cursor c=db.rawQuery("SELECT 1 FROM batch_receipts WHERE filename=?",new String[]{source.getName()})) {
            return c.moveToFirst();
        }
    }
    public boolean wasReceived(java.io.File source) {
        return received(getReadableDatabase(),source);
    }
    private void receipt(SQLiteDatabase db, java.io.File source) {
        ContentValues row=new ContentValues();row.put("filename",source.getName());
        db.insertOrThrow("batch_receipts",null,row);
    }
    private void archiveCurrent(SQLiteDatabase db, boolean allowInterrupted) throws java.io.IOException {
        try (Cursor c=db.rawQuery("SELECT total,done,exported FROM job WHERE id=1",null)) {
            if(!c.moveToFirst())return;
            if(!allowInterrupted&&(c.getInt(1)!=c.getInt(0)||c.getInt(2)!=1))
                throw new java.io.IOException("Önce mevcut taramayı tamamlayın ve kaydedin.");
            ContentValues row=new ContentValues();row.put("total",c.getInt(0));
            row.put("done",c.getInt(1));row.put("exported",c.getInt(2));
            row.put("archived_at",System.currentTimeMillis());
            long archive=db.insertOrThrow("job_history",null,row);
            db.execSQL("INSERT INTO queue_history(job_id,channel_id,url,name,result,width,height,detail,country,category) SELECT ?,id,url,name,result,width,height,detail,country,category FROM queue",new Object[]{archive});
        }
    }
    public boolean hasPending() {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT 1 FROM job WHERE exported=0 LIMIT 1", null)) {
            return c.moveToFirst();
        }
    }
    /** Start a fresh job only after the preceding one is durably closed. */
    public int replaceQueue(java.io.File source) throws java.io.IOException {return replaceQueue(source,false);}
    public int startFreshQueue(java.io.File source) throws java.io.IOException {return replaceQueue(source,true);}
    public void cancelQueue() throws java.io.IOException {
        SQLiteDatabase db=getWritableDatabase();db.beginTransactionNonExclusive();
        try{
            archiveCurrent(db,true);
            db.delete("queue",null,null);db.delete("job",null,null);db.delete("merge_output",null,null);
            db.setTransactionSuccessful();
        }finally{db.endTransaction();}
    }
    private static final class PlaylistEntry {
        String name="Kanal", country=null, category=null;
        void read(String line){
            boolean quoted=false; int comma=-1;
            for(int i=0;i<line.length();i++){char ch=line.charAt(i);if(ch=='"')quoted=!quoted;else if(ch==','&&!quoted){comma=i;break;}}
            name=comma<0?"Kanal":line.substring(comma+1).trim();
            String header=comma<0?line:line.substring(0,comma);
            country=attribute(header,"tvg-country");category=attribute(header,"group-title");
        }
        private static String attribute(String header,String key){
            java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:^|\\s)"+key+"\\s*=\\s*\"([^\"]*)\"",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(header);
            if(!m.find())return null;String value=m.group(1).trim();return value.isEmpty()?null:value;
        }
        void bind(SQLiteStatement insert,String url){
            insert.bindString(1,url);insert.bindString(2,name.isEmpty()?"Kanal":name);
            if(country==null)insert.bindNull(3);else insert.bindString(3,country);
            if(category==null)insert.bindNull(4);else insert.bindString(4,category);
        }
    }
    private int replaceQueue(java.io.File source,boolean fresh) throws java.io.IOException {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            if(received(db,source)){db.setTransactionSuccessful();return 0;}
            archiveCurrent(db,fresh);
            db.delete("queue", null, null);
            db.delete("job", null, null);
            db.delete("merge_output",null,null);
            int count = 0;
            PlaylistEntry entry = new PlaylistEntry();
            try (SQLiteStatement insert = db.compileStatement("INSERT OR IGNORE INTO queue(url,name,country,category) VALUES (?,?,?,?)");
                 java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(source), java.nio.charset.StandardCharsets.UTF_8), 32768)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.replace("\uFEFF", "").trim();
                    if (line.startsWith("#EXTINF")) {
                        entry.read(line);
                    } else if (line.startsWith("https://") || line.startsWith("http://")) {
                        entry.bind(insert,line);
                        if (insert.executeInsert() != -1) {
                            if (++count > 50000) throw new java.io.IOException("En fazla 50.000 kanal");
                        }
                        entry = new PlaylistEntry();
                    }
                }
            }
            if (count == 0) throw new java.io.IOException("Geçerli kanal yok");
            ContentValues job = new ContentValues(); job.put("id", 1); job.put("total", count);
            db.insertOrThrow("job", null, job);
            if(source.getName().startsWith("scan_new_")&&source.getName().contains("_merge_")){
                ContentValues output=new ContentValues();output.put("id",1);
                output.put("name","DILEKCI_BIRLESTIRILMIS_SONUC_"+System.currentTimeMillis()+"_"+java.util.UUID.randomUUID()+".m3u");
                db.insertOrThrow("merge_output",null,output);
            }
            receipt(db,source);
            db.setTransactionSuccessful();
            return count;
        } finally { db.endTransaction(); }
    }
    /** Add unique URLs to the current unfinished job, without touching results.
     * Returns -1 if the batch would exceed the existing 50,000-channel limit. */
    public int appendQueue(java.io.File source) throws java.io.IOException {
        SQLiteDatabase db=getWritableDatabase();db.beginTransactionNonExclusive();
        try{
            if(received(db,source)){db.setTransactionSuccessful();return 0;}
            int total;
            try(Cursor cursor=db.rawQuery("SELECT total FROM job WHERE id=1 AND exported=0 AND done<total",null)){
                if(!cursor.moveToFirst())return -1;
                total=cursor.getInt(0);
            }
            int added=0;PlaylistEntry entry=new PlaylistEntry();
            try(SQLiteStatement insert=db.compileStatement("INSERT OR IGNORE INTO queue(url,name,country,category) VALUES (?,?,?,?)");
                java.io.BufferedReader reader=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(source),java.nio.charset.StandardCharsets.UTF_8),32768)){
                String line;
                while((line=reader.readLine())!=null){
                    line=line.replace("\uFEFF","").trim();
                    if(line.startsWith("#EXTINF")){entry.read(line);}
                    else if(line.startsWith("https://")||line.startsWith("http://")){
                        entry.bind(insert,line);
                        if(insert.executeInsert()!=-1&&total+(++added)>50000)return -1;
                        entry=new PlaylistEntry();
                    }
                }
            }
            db.execSQL("UPDATE job SET total=total+? WHERE id=1",new Object[]{added});
            receipt(db,source);
            db.setTransactionSuccessful();return added;
        }finally{db.endTransaction();}
    }
    public Cursor mergeOutput(){
        return getReadableDatabase().rawQuery("SELECT name,uri,published FROM merge_output WHERE id=1",null);
    }
    public void rememberMergeOutput(String uri,boolean published){
        ContentValues row=new ContentValues();row.put("uri",uri);row.put("published",published?1:0);
        if(getWritableDatabase().update("merge_output",row,"id=1",null)!=1)
            throw new IllegalStateException("Birleştirilmiş sonuç kaydı bulunamadı");
    }
    public Cursor allChannels(){return getReadableDatabase().rawQuery("SELECT url,name,country,category FROM queue ORDER BY id",null);}
    public Cursor nextChannel() {
        return getReadableDatabase().rawQuery("SELECT id,url,name,country,category FROM queue WHERE result IS NULL ORDER BY id LIMIT 1", null);
    }
    public void complete(long id, String result, int width, int height) {
        complete(id,result,width,height,null);
    }
    public void complete(long id, String result, int width, int height, String detail) {
        if (result == null || result.startsWith("SYSTEM")) throw new IllegalArgumentException("Invalid channel result");
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            ContentValues v = new ContentValues(); v.put("result", result); v.put("width", width); v.put("height", height);
            if(detail!=null&&!detail.isEmpty())v.put("detail",detail.length()>300?detail.substring(0,300):detail);
            if (db.update("queue", v, "id=? AND result IS NULL", new String[]{Long.toString(id)}) != 1) throw new IllegalStateException("Channel already completed or missing");
            db.execSQL("UPDATE job SET done=done+1 WHERE id=1");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    public Cursor progress() { return getReadableDatabase().rawQuery("SELECT total,done,exported FROM job WHERE id=1", null); }
    public Cursor results() { return getReadableDatabase().rawQuery("SELECT id,url,name,result,width,height,country,category FROM queue WHERE result IS NOT NULL ORDER BY id", null); }
    public void markExported() {
        ContentValues v = new ContentValues(); v.put("exported", 1);
        if (getWritableDatabase().update("job", v, "id=1 AND done=total", null) != 1) throw new IllegalStateException("Scan incomplete");
    }
}
