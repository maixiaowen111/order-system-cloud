package com.example.stock.config;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Redisson 分布式锁配置。
 *
 * 注意：库存扣减/恢复的并发控制已经不再用它——改成了 DB 原子 UPDATE
 * （`UPDATE ... SET stock=stock-? WHERE stock>=?`，见 StockMapper/StockServiceImpl），
 * 那才是防超卖的唯一可靠闸门。这个 Bean 保留只是防止 redis 依赖空转，
 * 不再承担任何库存一致性职责。
 */
@Configuration
public class RedissonConfig {

    /** 地址可配置：本地默认，docker/生产用 REDISSON_ADDRESS 覆盖 */
    @Value("${redisson.address:redis://localhost:6379}")
    private String address;

    @Bean
    public RedissonClient redissonClient() {
        Config config = new Config();
        config.useSingleServer().setAddress(address);
        return Redisson.create(config);
    }
}
