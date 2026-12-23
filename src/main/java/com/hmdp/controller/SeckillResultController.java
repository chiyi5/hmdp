package com.hmdp.controller;

import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.seckill.SeckillResultService;
import com.hmdp.seckill.SeckillResultVO;
import com.hmdp.seckill.SeckillSseService;
import com.hmdp.seckill.SeckillUnauthorizedException;
import com.hmdp.utils.UserHolder;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import javax.annotation.Resource;

/** 秒杀结果查询与 SSE。 */
@RestController
@RequestMapping("/voucher-order")
public class SeckillResultController {

    @Resource
    private SeckillResultService resultService;

    @Resource
    private SeckillSseService sseService;

    @GetMapping("/result/{requestId}")
    public ResponseEntity<Result> result(@PathVariable("requestId") String requestId) {
        Long userId = currentUserId();
        SeckillResultVO result = resultService.query(requestId, userId);
        if (result == null) {
            return ResponseEntity.status(404).body(Result.fail("请求不存在或已过期"));
        }
        return ResponseEntity.ok(Result.ok(result));
    }

    @GetMapping("/stream/{requestId}")
    public SseEmitter stream(@PathVariable("requestId") String requestId) {
        return sseService.stream(requestId, currentUserId());
    }

    private Long currentUserId() {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            throw new SeckillUnauthorizedException();
        }
        return user.getId();
    }
}
