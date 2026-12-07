package com.qymusic.controller;

import com.qymusic.service.NeteaseHomeFeed;
import com.qymusic.service.QqHomeService;
import com.qymusic.service.KugouHomeService;
import com.qymusic.result.Result;
import jakarta.annotation.Resource;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

@RestController
public class PersonalHomeController {
    @Resource private QqHomeService qq;
    @Resource private KugouHomeService kugou;

    @PostMapping("/qq/user/home")
    public Result<NeteaseHomeFeed> qq(@RequestBody NeteaseUserController.HomeRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return Result.success(qq.load(request.cookie(), request.userId()));
    }
    @PostMapping("/kugou/user/home")
    public Result<NeteaseHomeFeed> kugou(@RequestBody NeteaseUserController.HomeRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "private, no-store");
        return Result.success(kugou.load(request.cookie(), request.userId()));
    }
}
