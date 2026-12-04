package com.qymusic.app.utils

import android.content.Context
import android.util.Log
import com.qymusic.app.BuildConfig
import com.qymusic.app.QYMusicApplication
import org.litepal.LitePal
import java.io.File

/**
 * 本地数据库结构迁移。
 *
 * <p>历史问题：FavoriteModel 新增 source 字段后没有同步提升 litepal.xml 的版本号，
 * 老用户设备上的 favoritemodel 表缺少该列，导致
 * `SELECT * FROM FavoriteModel WHERE musicId = ? AND source = ?` 直接抛
 * `no such column: source`，收藏判断失败后连搜索/首页一起报错。</p>
 *
 * <p>这里在应用启动时做一次幂等的兜底检查：缺列就补列，历史数据统一按旧音源 kw 回填，
 * 这样即使 LitePal 自动升级没有触发，也不会再出现缺列异常。</p>
 */
object DatabaseMigration {

  private const val TAG = "DatabaseMigration"

  /** LitePal 由类名生成的表名（全小写） */
  private const val FAVORITE_TABLE = "favoritemodel"

  private const val PREFS_NAME = "db_migration"
  private const val KEY_CHECKED_VERSION = "checked_version"

  /**
   * 旧版本数据库文件名是 music-killer.db，后续统一为 qy-music.db。
   *
   * <p>必须在 {@code LitePal.initialize()} 之前调用：先 rename（同一分区下是原子操作），
   * 失败时退回复制，避免老用户升级后收藏、历史记录丢失。</p>
   */
  fun migrateLegacyDatabaseName(context: Context = QYMusicApplication.context) {
    try {
      val newDb = context.getDatabasePath("qy-music.db")
      if (newDb.exists()) return
      val dir = newDb.parentFile ?: return
      val oldDb = File(dir, "music-killer.db")
      if (!oldDb.exists()) return

      dir.mkdirs()
      if (!oldDb.renameTo(newDb)) {
        oldDb.copyTo(newDb, overwrite = true)
      }

      // SQLite 的 WAL / SHM / 回滚日志要和主库同名，否则可能丢最近的写入
      for (suffix in listOf("-wal", "-shm", "-journal")) {
        val oldAux = File(dir, "music-killer.db$suffix")
        if (!oldAux.exists()) continue
        val newAux = File(dir, "qy-music.db$suffix")
        if (!oldAux.renameTo(newAux)) {
          oldAux.copyTo(newAux, overwrite = true)
        }
      }
      Log.i(TAG, "数据库文件已迁移为 qy-music.db")
    } catch (e: Exception) {
      // 迁移失败不能拦住启动，LitePal 仍会使用旧文件名建库
      Log.w(TAG, "数据库文件迁移失败，继续使用旧库", e)
    }
  }

  /**
   * 确保收藏表存在 source 列，并回填历史数据。
   *
   * 整个流程都包在 try/catch 里：迁移失败也不能拦住应用启动，
   * 后续查询本身也有容错处理。
   */
  fun ensureSchema() {
    // 每个版本只在升级后检查一次：原来每次冷启动都会对收藏表做全表 UPDATE，
    // 收藏数据多时会在主线程上扫描整张表。
    val prefs = QYMusicApplication.context
      .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    if (prefs.getInt(KEY_CHECKED_VERSION, 0) == BuildConfig.VERSION_CODE) {
      return
    }
    try {
      // 打开数据库；LitePal 会在这里完成建表与版本升级
      val db = LitePal.getDatabase()

      // 1.0.10 新增收藏歌单 / 歌手表：即使用户数据库版本号未同步升级，也保证表存在
      db.execSQL(
        "CREATE TABLE IF NOT EXISTS favoriteplaylistmodel (" +
          "id INTEGER PRIMARY KEY AUTOINCREMENT, playlistId INTEGER, name TEXT, " +
          "cover TEXT, author TEXT, \"desc\" TEXT, source TEXT, createAt INTEGER)"
      )
      db.execSQL(
        "CREATE TABLE IF NOT EXISTS favoriteartistmodel (" +
          "id INTEGER PRIMARY KEY AUTOINCREMENT, artistId INTEGER, name TEXT, " +
          "cover TEXT, source TEXT, createAt INTEGER)"
      )

      val columns = mutableSetOf<String>()
      db.rawQuery("PRAGMA table_info($FAVORITE_TABLE)", null).use { cursor ->
        val nameIndex = cursor.getColumnIndex("name")
        if (nameIndex >= 0) {
          while (cursor.moveToNext()) {
            columns.add(cursor.getString(nameIndex))
          }
        }
      }

      if (columns.isEmpty()) {
        // 表还没建出来，交给 LitePal 处理
        return
      }

      if (!columns.contains("source")) {
        db.execSQL("ALTER TABLE $FAVORITE_TABLE ADD COLUMN source TEXT")
        Log.i(TAG, "favoritemodel 已补充 source 列")
      }

      // 旧版本只有 kw 曲库，历史收藏的 source 为空时按 kw 回填，
      // 保证旧收藏能继续被识别为已收藏。
      db.execSQL("UPDATE $FAVORITE_TABLE SET source = 'kw' WHERE source IS NULL OR source = ''")

      // 检查成功才写标记；异常时下次启动会重试
      prefs.edit().putInt(KEY_CHECKED_VERSION, BuildConfig.VERSION_CODE).apply()
    } catch (e: Exception) {
      Log.w(TAG, "数据库结构检查失败，跳过", e)
    }
  }
}
