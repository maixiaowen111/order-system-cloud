package com.example.common.config;

import lombok.Data;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * 生产环境必填密钥校验：非 dev 环境启动时，检查关键环境变量都已设置且不是开发默认值。
 *
 * 用法：各服务在 application.yml 配自己需要的密钥（见各服务 app.required-env.secrets）：
 *   app:
 *     required-env:
 *       secrets:
 *         DB_PASSWORD: "123456"             # 开发默认值，生产绝不能沿用
 *         INTERNAL_API_KEY: "..."           # 同上
 *   dev 环境（默认）跳过校验，本地 docker-compose 不受影响；
 *   生产部署必须 export 这些环境变量，否则启动即失败（fail-fast），绝不带默认密码上线。
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.required-env")
public class RequiredEnvValidator implements ApplicationRunner {

    /** 环境变量名 → 该变量的开发默认值（非 dev 环境绝不能用的值） */
    private Map<String, String> secrets = new LinkedHashMap<>();

    @Value("${spring.profiles.active:dev}")
    private String activeProfile = "dev";

    @Override
    public void run(ApplicationArguments args) {
        check(System::getenv);
    }

    /** 可测：env 函数可注入，不依赖真实环境变量 */
    void check(Function<String, String> env) {
        if ("dev".equals(activeProfile)) {
            return;
        }
        for (Map.Entry<String, String> entry : secrets.entrySet()) {
            String value = env.apply(entry.getKey());
            if (value == null || value.isBlank() || entry.getValue().equals(value)) {
                throw new IllegalStateException("生产环境必须设置环境变量 " + entry.getKey()
                        + "（且不能使用开发默认值 " + entry.getValue() + "）。请检查部署环境。");
            }
        }
    }
}
