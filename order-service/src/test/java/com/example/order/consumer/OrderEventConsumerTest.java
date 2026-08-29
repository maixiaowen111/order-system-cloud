package com.example.order.consumer;

import com.example.order.mapper.MessageProcessRecordMapper;
import com.example.order.service.OrderEventProcessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 可靠消费三重防线验证（mock mapper，不碰真库）：
 *   防线 1 前置检查：已处理（SUCCESS）跳过、正在处理（PROCESSING）抛异常等重投
 *   防线 2 事务体：业务处理在独立 bean（OrderEventProcessService，@Transactional 经代理生效）
 *   兜底：消息体解析失败记录死信 FAIL，不无限重试
 *   并发：唯一索引冲突（DuplicateKeyException）→ 抛异常等重投
 */
class OrderEventConsumerTest {

    private MessageProcessRecordMapper processRecordMapper;
    private OrderEventProcessService processService;
    private OrderEventConsumer consumer;

    @BeforeEach
    void setUp() {
        processRecordMapper = mock(MessageProcessRecordMapper.class);
        processService = mock(OrderEventProcessService.class);
        consumer = new OrderEventConsumer(processRecordMapper, new ObjectMapper(), processService);
    }

    private static MessageExt msg(String body) {
        MessageExt m = new MessageExt();
        m.setMsgId("MSG-1");
        m.setBody(body.getBytes(StandardCharsets.UTF_8));
        return m;
    }

    private static MessageExt msg() {
        return msg("{\"orderNo\":\"NO1\",\"userId\":5,\"totalAmount\":100}");
    }

    @Test
    void 已处理成功_直接跳过_不再执行事务() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(true);

        consumer.onMessage(msg());

        verify(processService, never()).doProcess(anyString(), anyString(), any(), any());
    }

    @Test
    void 正在被另一消费者处理_抛异常等Broker重投() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(false);
        when(processRecordMapper.existsProcessing("MSG-1")).thenReturn(true);

        Throwable t = catchThrowable(() -> consumer.onMessage(msg()));

        // 不 ACK → Broker 稍后重投 → 重投时要么 SUCCESS（别人处理完）要么无记录（别人回滚）
        assertThat(t).isInstanceOf(RuntimeException.class);
        verify(processService, never()).doProcess(anyString(), anyString(), any(), any());
    }

    @Test
    void 消息体解析失败_记录死信FAIL_不无限重试() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(false);
        when(processRecordMapper.existsProcessing("MSG-1")).thenReturn(false);

        consumer.onMessage(msg("不是 JSON{{{"));

        // 死信入库（不抛异常 → 直接 ACK，不会永远重投同一个坏消息）
        verify(processRecordMapper).insert(argThat(r ->
                "MSG-1".equals(r.getMsgId()) && "FAIL".equals(r.getStatus())));
        verify(processService, never()).doProcess(anyString(), anyString(), any(), any());
    }

    @Test
    void 正常消息_经代理调用事务处理() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(false);
        when(processRecordMapper.existsProcessing("MSG-1")).thenReturn(false);

        consumer.onMessage(msg());

        verify(processService).doProcess(eq("MSG-1"), eq("NO1"), eq(5L), any());
    }

    @Test
    void 并发抢占_唯一索引冲突_抛异常等重投() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(false);
        when(processRecordMapper.existsProcessing("MSG-1")).thenReturn(false);
        // 两个消费者同时通过防线 1，但只有一个能插入 PROCESSING（uk_msg_id）
        // doProcess 返回 void：用 doThrow().when() 而非 when().thenThrow()
        doThrow(new DuplicateKeyException("uk_msg_id"))
                .when(processService).doProcess(anyString(), anyString(), any(), any());

        Throwable t = catchThrowable(() -> consumer.onMessage(msg()));

        // 抛异常 → 不 ACK → 重投时防线 1 检查状态：SUCCESS 或 PROCESSING
        assertThat(t).isInstanceOf(RuntimeException.class);
    }

    @Test
    void 业务处理异常_抛异常等重投() {
        when(processRecordMapper.existsSuccess("MSG-1")).thenReturn(false);
        when(processRecordMapper.existsProcessing("MSG-1")).thenReturn(false);
        doThrow(new RuntimeException("积分服务不可用"))
                .when(processService).doProcess(anyString(), anyString(), any(), any());

        Throwable t = catchThrowable(() -> consumer.onMessage(msg()));

        // 事务体抛异常 → PROCESSING 回滚 → 重投时防线 1 发现未处理，干净重来
        assertThat(t).isInstanceOf(RuntimeException.class);
    }
}
