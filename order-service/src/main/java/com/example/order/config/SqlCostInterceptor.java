package com.example.order.config;

import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.plugin.*;
import org.apache.ibatis.session.ResultHandler;
import org.springframework.stereotype.Component;

import java.sql.Statement;
import java.util.Properties;

/**
 * SQL 执行耗时拦截器 — MyBatis 插件
 *
 * 为什么不用 Druid Filter 就够了？
 *   Druid 的 stat filter 在数据源层面统计，拿不到 MyBatis 层面的 SQL（参数已填充）。
 *   这个拦截器拦截 StatementHandler，能拿到完整 SQL 和执行耗时，
 *   与 Druid 互补：Druid 看面板，这里看日志。
 *
 * 面试能说的点：
 *   - 基于 MyBatis Plugin 机制（JDK 动态代理），拦截 StatementHandler
 *   - 超过阈值打 WARN 日志，方便日志系统（ELK/Splunk）告警
 *   - 配合 Druid 监控面板，一个实时看，一个离线查日志
 */
@Slf4j
@Component
@Intercepts({
        @Signature(type = StatementHandler.class, method = "query",
                args = {Statement.class, ResultHandler.class}),
        @Signature(type = StatementHandler.class, method = "update",
                args = {Statement.class}),
        @Signature(type = StatementHandler.class, method = "batch",
                args = {Statement.class})
})
public class SqlCostInterceptor implements Interceptor {

    /** 慢 SQL 阈值（毫秒），超过这个值打印 WARN */
    private static final long SLOW_THRESHOLD = 1000L;

    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        StatementHandler handler = (StatementHandler) invocation.getTarget();
        BoundSql boundSql = handler.getBoundSql();
        String sql = boundSql.getSql().replaceAll("\\s+", " ").trim();

        long start = System.currentTimeMillis();
        Object result = invocation.proceed();   // 执行真正的 SQL
        long cost = System.currentTimeMillis() - start;

        if (cost >= SLOW_THRESHOLD) {
            log.warn("[慢SQL] 耗时 {}ms | 参数 {} | SQL: {}",
                    cost, boundSql.getParameterObject(), sql);
        } else {
            log.debug("[SQL] {}ms | {}", cost, sql);
        }

        return result;
    }

    @Override
    public Object plugin(Object target) {
        return Plugin.wrap(target, this);
    }

    @Override
    public void setProperties(Properties properties) {
        // 可通过 mybatis-config.xml 传入配置
    }
}
