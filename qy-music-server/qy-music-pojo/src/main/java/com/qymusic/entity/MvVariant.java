package com.qymusic.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

@Data
@Accessors(chain = true)
@Schema(description = "MV 清晰度")
public class MvVariant {

    @Schema(description = "展示名称", example = "1080P")
    private String label;

    @Schema(description = "可直接播放的视频地址")
    private String url;

    @Schema(description = "视频容器格式", example = "mp4")
    private String format;

    @Schema(description = "文件大小，单位字节")
    private Long size;
}
