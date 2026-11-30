package com.qymusic.mapper;

import com.qymusic.entity.CrashReport;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

/**
 * 崩溃反馈入库。
 */
@Mapper
public interface CrashReportMapper {

    @Insert("""
            INSERT INTO crash_report
                (version_name, version_code, sdk, system_info, content, client_id, ip)
            VALUES
                (#{versionName}, #{versionCode}, #{sdk}, #{systemInfo}, #{content}, #{clientId}, #{ip})
            """)
    int insert(CrashReport report);
}
