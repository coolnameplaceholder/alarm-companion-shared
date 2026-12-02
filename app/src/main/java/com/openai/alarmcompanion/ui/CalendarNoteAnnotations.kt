package com.openai.alarmcompanion.ui

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.openai.alarmcompanion.reconcile.MutationScope

/** Device-local presentation metadata. Calendar DESCRIPTION remains the body authority. */
data class CalendarNoteAnnotation(val noteTitle:String?,val notesPreview:String,val revision:Long)

class CalendarNoteAnnotations(context:Context):SQLiteOpenHelper(context.applicationContext,"calendar_note_annotations.db",null,1){
    override fun onCreate(db:SQLiteDatabase){
        db.execSQL("""CREATE TABLE annotations(event_id INTEGER NOT NULL, instance_start_ms INTEGER NOT NULL, scope TEXT NOT NULL, revision INTEGER NOT NULL, request_id TEXT NOT NULL, note_title TEXT, notes_preview TEXT NOT NULL DEFAULT 'body', PRIMARY KEY(event_id,instance_start_ms,scope))""")
        db.execSQL("""CREATE TABLE annotation_requests(request_id TEXT PRIMARY KEY NOT NULL, event_id INTEGER NOT NULL, instance_start_ms INTEGER NOT NULL, scope TEXT NOT NULL, revision INTEGER NOT NULL, note_title TEXT, notes_preview TEXT NOT NULL)""")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=Unit

    fun get(eventId:Long,instanceStartMs:Long,scope:MutationScope=MutationScope.THIS_OCCURRENCE):CalendarNoteAnnotation?=
        readableDatabase.query("annotations",null,"event_id=? AND instance_start_ms=? AND scope=?",arrayOf(eventId.toString(),instanceStartMs.toString(),scope.name),null,null,null).use{c->
            if(!c.moveToFirst())null else CalendarNoteAnnotation(if(c.isNull(c.getColumnIndexOrThrow("note_title")))null else c.getString(c.getColumnIndexOrThrow("note_title")),c.getString(c.getColumnIndexOrThrow("notes_preview")),c.getLong(c.getColumnIndexOrThrow("revision")))
        }

    fun effective(eventId:Long,instanceStartMs:Long):CalendarNoteAnnotation? =
        get(eventId,instanceStartMs) ?: readableDatabase.query("annotations",null,"event_id=? AND scope=? AND instance_start_ms<=?",arrayOf(eventId.toString(),MutationScope.THIS_AND_FOLLOWING.name,instanceStartMs.toString()),null,null,"instance_start_ms DESC","1").use{c->
            if(!c.moveToFirst())null else CalendarNoteAnnotation(if(c.isNull(c.getColumnIndexOrThrow("note_title")))null else c.getString(c.getColumnIndexOrThrow("note_title")),c.getString(c.getColumnIndexOrThrow("notes_preview")),c.getLong(c.getColumnIndexOrThrow("revision")))
        }

    fun save(eventId:Long,instanceStartMs:Long,scope:MutationScope,expectedRevision:Long,requestId:String,noteTitle:String?,notesPreview:String):CalendarNoteAnnotation{
        require(noteTitle==null||noteTitle.length<=200)
        require(notesPreview in setOf("body","title"))
        val db=writableDatabase;db.beginTransaction()
        try{
            val prior=db.query("annotation_requests",null,"request_id=?",arrayOf(requestId),null,null,null).use{c->
                if(!c.moveToFirst())null else listOf(c.getString(c.getColumnIndexOrThrow("event_id")),c.getString(c.getColumnIndexOrThrow("instance_start_ms")),c.getString(c.getColumnIndexOrThrow("scope")),c.getString(c.getColumnIndexOrThrow("revision")),if(c.isNull(c.getColumnIndexOrThrow("note_title")))null else c.getString(c.getColumnIndexOrThrow("note_title")),c.getString(c.getColumnIndexOrThrow("notes_preview")))
            }
            if(prior!=null){
                if(prior[0]!=eventId.toString()||prior[1]!=instanceStartMs.toString()||prior[2]!=scope.name||prior[4]!=noteTitle||prior[5]!=notesPreview)error("request_id_reused")
                db.setTransactionSuccessful();return CalendarNoteAnnotation(noteTitle,notesPreview,prior[3]!!.toLong())
            }
            val current=db.query("annotations",arrayOf("revision","request_id","note_title","notes_preview"),"event_id=? AND instance_start_ms=? AND scope=?",arrayOf(eventId.toString(),instanceStartMs.toString(),scope.name),null,null,null).use{c->
                if(!c.moveToFirst())null else listOf(c.getString(0),c.getString(1),if(c.isNull(2))null else c.getString(2),c.getString(3))
            }
            if(current?.get(1)==requestId){
                if(current[2]!=noteTitle||current[3]!=notesPreview)error("request_id_reused")
                db.setTransactionSuccessful();return CalendarNoteAnnotation(noteTitle,notesPreview,current[0]!!.toLong())
            }
            if((current?.get(0)?.toLong()?:0L)!=expectedRevision)error("annotation_revision_conflict")
            val values=ContentValues().apply{put("event_id",eventId);put("instance_start_ms",instanceStartMs);put("scope",scope.name);put("revision",expectedRevision+1);put("request_id",requestId);if(noteTitle==null)putNull("note_title") else put("note_title",noteTitle);put("notes_preview",notesPreview)}
            db.insertWithOnConflict("annotations",null,values,SQLiteDatabase.CONFLICT_REPLACE)
            db.insertOrThrow("annotation_requests",null,ContentValues().apply{put("request_id",requestId);put("event_id",eventId);put("instance_start_ms",instanceStartMs);put("scope",scope.name);put("revision",expectedRevision+1);if(noteTitle==null)putNull("note_title") else put("note_title",noteTitle);put("notes_preview",notesPreview)})
            db.setTransactionSuccessful();return CalendarNoteAnnotation(noteTitle,notesPreview,expectedRevision+1)
        }finally{db.endTransaction()}
    }
}
