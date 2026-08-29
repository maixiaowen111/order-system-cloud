package com.example.stock.service.impl;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.example.common.exception.BusinessException;
import com.example.stock.entity.Stock;
import com.example.stock.mapper.StockMapper;
import com.example.stock.service.StockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 MySQL 集成测试（mvn -P it test 才跑——@EnabledIfSystemProperty 门控，
 * 默认 mvn test 该属性不存在，整个测试类被跳过，不进 CI/日常构建）。
 *
 * 验证的命题：stock-service 在「单个 @Transactional 方法内 catch DuplicateKeyException
 * 做幂等回放」这条路线上，会不会因为 Spring 把事务标记成 rollback-only 而抛出
 * UnexpectedRollbackException。
 *
 * 分析结论（本测试用真实 MySQL 证明）：
 *   · Spring 只在「异常穿过 @Transactional 事务拦截器边界」时才把事务标记 rollback-only。
 *   · 本实现的 catch 在方法内部，DuplicateKeyException 没逃出方法，事务拦截器看不到它，
 *     因此不会标记 rollback-only → 提交成功，第二个同键请求走回放分支返回原价，绝不双扣。
 *   · 会触发 UnexpectedRollbackException 的是「内层 @Transactional(REQUIRED) 抛异常被外层
 *     catch」或 JPA/Hibernate 场景（它们内部用 EntityManager 会主动标 rollback-only）——
 *     本实现是 MyBatis + 单层事务，不在此列。
 *
 * 若分析相反（第二个 deduct 真抛 UnexpectedRollbackException），本测试直接红，暴露问题。
 *
 * 上下文用 @ContextConfiguration（而非 @SpringBootTest）：手动只导入 数据源+事务+MyBatis-Plus+
 * JdbcTemplate+服务，不启用自动配置——Nacos/Redisson/Web 这些会连中间件的配置全部不加载。
 */
@EnabledIfSystemProperty(named = "it", matches = "true")
@Testcontainers
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = StockServiceItTest.StockItConfig.class)
class StockServiceItTest {

    @Configuration
    @Import({
            DataSourceAutoConfiguration.class,
            DataSourceTransactionManagerAutoConfiguration.class,
            JdbcTemplateAutoConfiguration.class,
            MybatisPlusAutoConfiguration.class,
            StockServiceImpl.class,
    })
    @MapperScan("com.example.stock.mapper")
    static class StockItConfig {
    }

    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.29")
            .withDatabaseName("order_db")
            .withUsername("test")
            .withPassword("test");

    @DynamicPropertySource
    static void datasourceProps(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired
    StockService stockService;
    @Autowired
    StockMapper stockMapper;
    @Autowired
    JdbcTemplate jdbcTemplate;

    @BeforeEach
    void initSchema() {
        // 每次测试重建干净的表：t_product（含 StockMapper 用的 status/deleted 列）+ 幂等表
        jdbcTemplate.execute("DROP TABLE IF EXISTS t_stock_operation");
        jdbcTemplate.execute("DROP TABLE IF EXISTS t_product");
        jdbcTemplate.execute("CREATE TABLE t_product (" +
                "id bigint NOT NULL AUTO_INCREMENT, " +
                "name varchar(200) NOT NULL, " +
                "price decimal(10,2) NOT NULL, " +
                "stock int NOT NULL DEFAULT 0, " +
                "status tinyint NOT NULL DEFAULT 1, " +
                "deleted tinyint NOT NULL DEFAULT 0, " +
                "PRIMARY KEY (id)) ENGINE=InnoDB");
        jdbcTemplate.execute("CREATE TABLE t_stock_operation (" +
                "id bigint NOT NULL AUTO_INCREMENT, " +
                "order_no varchar(32) NOT NULL, " +
                "product_id bigint NOT NULL, " +
                "operation varchar(16) NOT NULL, " +
                "quantity int NOT NULL, " +
                "stock_after int NULL, " +
                "price decimal(10,2) NULL, " +
                "create_time datetime NOT NULL DEFAULT CURRENT_TIMESTAMP, " +
                "PRIMARY KEY (id), " +
                "UNIQUE KEY uk_biz_key (order_no, product_id, operation)) ENGINE=InnoDB");
        jdbcTemplate.update("INSERT INTO t_product (id, name, price, stock, status, deleted) " +
                "VALUES (1, '手机', 8999.00, 10, 1, 0)");
    }

    @Test
    void 同键重复扣减_回放不双扣_不触发UnexpectedRollbackException() {
        BigDecimal first = stockService.deduct("NO1", 1L, 2);
        // 同键重试：insertClaim 撞唯一键抛 DuplicateKeyException → 方法内 catch → 回放。
        // 若这个异常把事务标记成 rollback-only，这里提交时就会抛 UnexpectedRollbackException。
        BigDecimal second = stockService.deduct("NO1", 1L, 2);

        assertThat(first).isEqualByComparingTo(second);   // 价格不变，订单金额不受重试影响
        assertThat(stockMapper.selectById(1L).getStock()).isEqualTo(8);   // 只扣了一次：10-2，不是 6
    }

    @Test
    void 同键重复恢复_跳过不双还() {
        stockService.deduct("NO2", 1L, 2);    // 10 → 8
        stockService.restore("NO2", 1L, 2);   // 8 → 10
        stockService.restore("NO2", 1L, 2);   // 同键重试 → 幂等跳过，绝不凭空加库存

        assertThat(stockMapper.selectById(1L).getStock()).isEqualTo(10);   // 不是 12
    }

    @Test
    void 真库扣减持久化_结果落库供回放() {
        stockService.deduct("NO3", 1L, 3);    // 10 → 7

        // 幂等记录已回填（stock_after/price），同键重试能拿到原价
        Integer stockAfter = jdbcTemplate.queryForObject(
                "SELECT stock_after FROM t_stock_operation WHERE order_no='NO3' AND operation='DEDUCT'",
                Integer.class);
        assertThat(stockAfter).isEqualTo(7);
        Stock stock = stockMapper.selectById(1L);
        assertThat(stock.getStock()).isEqualTo(7);
    }

    @Test
    void 同键扣减_数量不一致_报参数冲突() {
        stockService.deduct("NO4", 1L, 2);    // 已按数量 2 扣过

        // 同一幂等键再传数量 3 → 必须明确报"参数冲突"，不能静默回放原价
        assertThatThrownBy(() -> stockService.deduct("NO4", 1L, 3))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("参数冲突").contains("数量");
                });
        // 且库存仍是 10-2=8，绝没按 3 再扣一次
        assertThat(stockMapper.selectById(1L).getStock()).isEqualTo(8);
    }

    @Test
    void 同键恢复_数量不一致_报参数冲突() {
        stockService.deduct("NO5", 1L, 2);    // 10 → 8
        stockService.restore("NO5", 1L, 2);   // 8 → 10（已按数量 2 恢复过）

        // 同一幂等键再传数量 3 → 明确报"参数冲突"，不能静默跳过
        assertThatThrownBy(() -> stockService.restore("NO5", 1L, 3))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("参数冲突").contains("数量");
                });
        assertThat(stockMapper.selectById(1L).getStock()).isEqualTo(10);   // 没按 3 再恢复
    }
}
