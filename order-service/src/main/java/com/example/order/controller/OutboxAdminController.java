package com.example.order.controller;

import com.example.common.Result;
import com.example.order.scheduler.EventRetryScheduler;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Outbox 运维管理端点 —— 只走 /internal/**，由 InternalKeyInterceptor 校验服务凭证，
 * 网关不路由、公网不可达。人工重试入口：排除了故障原因后，把死信 FAIL 事件复位重发，
 * 兜住自动重试已放弃、但必须送达的下游通知/库存恢复。
 */
@RestController
@RequestMapping("/internal/outbox")
@RequiredArgsConstructor
public class OutboxAdminController {

    private final EventRetryScheduler eventRetryScheduler;

    @PostMapping("/{id}/requeue")
    public Result<Void> requeue(@PathVariable Long id) {
        eventRetryScheduler.requeueFailedEvent(id);
        return Result.success();
    }
}
