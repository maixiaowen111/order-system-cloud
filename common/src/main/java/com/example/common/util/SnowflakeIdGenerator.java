package com.example.common.util;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.function.LongSupplier;

/**
 * 雪花算法 + 基因法 订单号生成器
 *
 * 位布局（64 位 long，符号位恒 0）：
 *   [1 符号位][41 位时间戳][5 位 workerId][9 位序号][8 位基因]
 *
 * 为什么不用自增 / UUID：
 *   自增：暴露业务量、可遍历被爬、多库分表下自增键互相冲突；
 *   UUID：全局唯一但完全随机无序，B+Tree 主键插入频繁页分裂、范围查询不友好。
 *   雪花：趋势递增（顺序插入友好）+ 全局唯一 + 分布式下不依赖数据库自增。
 *
 * 基因法（解决分库分表后的广播查询）：
 *   低 8 位基因 = userId 低 8 位（等价 userId % 256）。拿到任意订单号，`& 0xFF`
 *   就能算出它属于哪个分片 → 按订单号查单直接路由到目标分片，不用广播到所有分片。
 *   代价：每个分片每毫秒最多 512 个订单号（9 位序号），对下单场景绰绰有余。
 */
@Component
public class SnowflakeIdGenerator {

    /** 基因位数：低 8 位存分片号 */
    public static final int GENE_BITS = 8;
    /** 分片数 = 2^8 = 256 */
    public static final long SHARD_COUNT = 1L << GENE_BITS;
    private static final long GENE_MASK = SHARD_COUNT - 1;

    private static final long WORKER_ID_BITS = 5L;
    private static final long MAX_WORKER_ID = -1L ^ (-1L << WORKER_ID_BITS);      // 31
    /** 序号总空间 17 位：高 9 位做序号，低 8 位留给基因 */
    private static final long SEQ_SPACE_BITS = 17L;
    private static final long SEQ_BITS = SEQ_SPACE_BITS - GENE_BITS;              // 9
    private static final long SEQ_MASK = -1L ^ (-1L << SEQ_BITS);                 // 511
    private static final long WORKER_SHIFT = SEQ_SPACE_BITS;                      // 17
    private static final long TIMESTAMP_SHIFT = WORKER_ID_BITS + SEQ_SPACE_BITS;  // 22

    /** 自定义纪元 2026-01-01 00:00:00 UTC，41 位时间戳可覆盖约 69 年 */
    private static final long EPOCH = 1767139200000L;

    private final long workerId;
    private final LongSupplier timeSource;
    private long lastTimestamp = -1L;
    private long sequence = 0L;

    @Autowired
    public SnowflakeIdGenerator(@Value("${snowflake.worker-id:1}") long workerId) {
        this(workerId, System::currentTimeMillis);
    }

    /** 测试用：注入可控时间源，把「时钟回拨 / 同毫秒爆号」变成确定性的 */
    SnowflakeIdGenerator(long workerId, LongSupplier timeSource) {
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException("workerId 必须在 [0, 31]，实际：" + workerId);
        }
        this.workerId = workerId;
        this.timeSource = timeSource;
    }

    /**
     * 生成带基因的雪花号：低 8 位嵌入 userId 推导的分片号。
     * 唯一性：同毫秒内靠 9 位序号递增（满 512 等到下一毫秒），跨毫秒靠时间戳、跨节点靠 workerId。
     *
     * @param userId 用户 ID，其低 8 位作为基因（分片号）嵌入订单号
     */
    public synchronized long nextId(long userId) {
        long timestamp = timeSource.getAsLong();
        if (timestamp < lastTimestamp) {
            throw new IllegalStateException(
                    "时钟回拨 " + (lastTimestamp - timestamp) + "ms，拒绝生成（防 ID 重复）");
        }
        if (timestamp == lastTimestamp) {
            sequence = (sequence + 1) & SEQ_MASK;
            if (sequence == 0) {
                timestamp = waitNextMillis(lastTimestamp);
            }
        } else {
            sequence = 0L;
        }
        lastTimestamp = timestamp;

        long gene = userId & GENE_MASK;   // 基因 = 用户 ID 低 8 位（等价 userId % 256）
        return ((timestamp - EPOCH) << TIMESTAMP_SHIFT)
                | (workerId << WORKER_SHIFT)
                | (sequence << GENE_BITS)
                | gene;
    }

    /** 从订单号反推分片号：低 8 位即基因（userId 推导的分片），按订单号查单直接路由 */
    public static long shardOf(long orderId) {
        return orderId & GENE_MASK;
    }

    private long waitNextMillis(long lastTimestamp) {
        long timestamp = timeSource.getAsLong();
        while (timestamp <= lastTimestamp) {
            timestamp = timeSource.getAsLong();
        }
        return timestamp;
    }
}
