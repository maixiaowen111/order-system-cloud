package com.example.common.util;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 雪花 + 基因 ID 生成器测试（注入可控时间源，把时间相关的边界变成确定性用例）：
 *   唯一性：同毫秒靠 9 位序号、满 512 等下一毫秒，跨毫秒靠时间戳，跨节点靠 workerId
 *   基因：低 8 位 = userId % 256，拿到 ID 直接反推分片，防分库分表的广播查询
 *   安全：时钟回拨拒绝生成、workerId 越界拒绝构造
 */
class SnowflakeIdGeneratorTest {

    /** 每 512 次调用前进 1ms：保证同毫秒只产生 512 个序号、够下一毫秒才变时间戳 */
    private static LongSupplier advancingTime() {
        AtomicInteger calls = new AtomicInteger();
        return () -> 1_000_000L + calls.getAndIncrement() / 512;
    }

    @Test
    void 十万个雪花号_全局唯一_混合用户() {
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(1, advancingTime());
        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < 100_000; i++) {
            ids.add(gen.nextId(i % 1000));   // 混合 1000 个用户，基因各不相同
        }
        assertThat(ids).hasSize(100_000);
    }

    @Test
    void 基因可反推分片_低8位等于userId取模() {
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(1, advancingTime());
        for (long userId = 0; userId < 10_000; userId++) {
            long id = gen.nextId(userId);
            assertThat(SnowflakeIdGenerator.shardOf(id))
                    .as("userId=%s 的订单号应携带它推导的分片号", userId)
                    .isEqualTo(userId & 0xFF);
        }
    }

    @Test
    void 同毫秒序号满512_第513个等到下一毫秒_仍不重复() {
        AtomicInteger calls = new AtomicInteger();
        LongSupplier time = () -> calls.getAndIncrement() < 512 ? 5_000L : 5_001L;
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(1, time);

        Set<Long> ids = new HashSet<>();
        for (int i = 0; i < 513; i++) {
            ids.add(gen.nextId(1L));
        }
        assertThat(ids).hasSize(513);   // 序号溢出时等待时间推进，绝不在同一毫秒内重复
    }

    @Test
    void 不同workerId_同一毫秒不冲突() {
        SnowflakeIdGenerator g0 = new SnowflakeIdGenerator(0, () -> 5_000L);
        SnowflakeIdGenerator g1 = new SnowflakeIdGenerator(1, () -> 5_000L);

        long a = g0.nextId(1L);
        long b = g1.nextId(1L);

        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void 时间推进后新号更大_趋势递增() {
        int[] t = {5_000, 5_002};
        AtomicInteger idx = new AtomicInteger();
        LongSupplier time = () -> t[idx.getAndIncrement() % 2];
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(1, time);

        long first = gen.nextId(1L);
        long second = gen.nextId(1L);   // 2ms 后

        assertThat(second).isGreaterThan(first);
    }

    @Test
    void 时钟回拨_拒绝生成防ID重复() {
        int[] t = {5_000, 4_000};   // 第二次时钟回拨 1000ms
        AtomicInteger idx = new AtomicInteger();
        LongSupplier time = () -> t[idx.getAndIncrement() % 2];
        SnowflakeIdGenerator gen = new SnowflakeIdGenerator(1, time);

        gen.nextId(1L);

        assertThatThrownBy(() -> gen.nextId(1L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("时钟回拨");
    }

    @Test
    void workerId越界_构造拒绝() {
        assertThatThrownBy(() -> new SnowflakeIdGenerator(32, () -> 5_000L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SnowflakeIdGenerator(-1, () -> 5_000L))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
