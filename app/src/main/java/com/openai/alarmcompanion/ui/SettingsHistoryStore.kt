package com.openai.alarmcompanion.ui

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SettingsHistoryEntry(val setting:String,val oldValue:String,val newValue:String,val changedAt:Long,val source:String)

/** Append-only, local audit history. It is searchable and never becomes alarm authority. */
class SettingsHistoryStore(context:Context){
    private val helper=Helper(context.applicationContext.createDeviceProtectedStorageContext())
    fun record(setting:String,oldValue:String,newValue:String,source:String="Settings"){
        if(oldValue==newValue)return
        helper.writableDatabase.insertOrThrow("settings_history",null,ContentValues().apply{
            put("setting_name",setting);put("old_value",oldValue);put("new_value",newValue);put("changed_at",System.currentTimeMillis());put("source",source)
        })
    }
    fun search(query:String,limit:Int=100):List<SettingsHistoryEntry>{
        val value="%${query.trim().replace("\\","\\\\").replace("%","\\%").replace("_","\\_")}%"
        return helper.readableDatabase.query("settings_history",arrayOf("setting_name","old_value","new_value","changed_at","source"),
            "?='' OR setting_name LIKE ? ESCAPE '\\' OR old_value LIKE ? ESCAPE '\\' OR new_value LIKE ? ESCAPE '\\'",arrayOf(query.trim(),value,value,value),null,null,"changed_at DESC",limit.coerceIn(1,500).toString()).use{c->buildList{while(c.moveToNext())add(SettingsHistoryEntry(c.getString(0),c.getString(1),c.getString(2),c.getLong(3),c.getString(4)))}}
    }
    private class Helper(context:Context):SQLiteOpenHelper(context,"settings_history.db",null,1){
        override fun onCreate(db:SQLiteDatabase){db.execSQL("CREATE TABLE settings_history(id INTEGER PRIMARY KEY AUTOINCREMENT,setting_name TEXT NOT NULL,old_value TEXT NOT NULL,new_value TEXT NOT NULL,changed_at INTEGER NOT NULL,source TEXT NOT NULL)");db.execSQL("CREATE INDEX idx_settings_history_changed ON settings_history(changed_at DESC)")}
        override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=Unit
    }
}
