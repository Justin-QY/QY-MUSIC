package com.qymusic.entity;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.ArrayList;
import java.util.List;

@Data
@Accessors(chain = true)
@Schema(description = "MV 播放信息")
public class MvInfo {

    private String source;
    private String title;
    private String artist;
    private String cover;
    private Integer duration;
    private String mvId;
    private List<MvVariant> variants = new ArrayList<>();
}
