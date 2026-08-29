package com.example.common.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 生产密钥启动校验测试：dev 跳过；非 dev 必须设置环境变量且不能用开发默认值。
 * check(Function) 版本可注入环境，不依赖真实环境变量，任意机器都能绿。
 */
class RequiredEnvValidatorTest {

    private RequiredEnvValidator validator(Map<String, String> secrets, String profile) {
        RequiredEnvValidator v = new RequiredEnvValidator();
        v.setSecrets(secrets);
        v.setActiveProfile(profile);
        return v;
    }

    @Test
    void dev环境_跳过校验() {
        RequiredEnvValidator v = validator(
                Map.of("DB_PASSWORD", "123456"), "dev");

        v.check(name -> null);  // 即便环境变量缺失也不报错
    }

    @Test
    void 非dev_环境变量缺失_启动失败() {
        // LinkedHashMap 保证迭代顺序确定（validator 按顺序报第一个缺失的变量）
        Map<String, String> secrets = new LinkedHashMap<>();
        secrets.put("DB_PASSWORD", "123456");
        secrets.put("DRUID_ADMIN_PASSWORD", "admin123");
        RequiredEnvValidator v = validator(secrets, "prod");

        assertThatThrownBy(() -> v.check(name -> null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB_PASSWORD");
    }

    @Test
    void 非dev_环境变量是开发默认值_启动失败() {
        RequiredEnvValidator v = validator(Map.of("DB_PASSWORD", "123456"), "prod");

        assertThatThrownBy(() -> v.check(name -> "123456"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不能使用开发默认值");
    }

    @Test
    void 非dev_全部设置且非默认值_通过() {
        RequiredEnvValidator v = validator(
                Map.of("DB_PASSWORD", "123456", "INTERNAL_API_KEY", "dev-key"), "prod");

        // 项目 target 是 Java 8，不能用 switch 表达式，这里用等价的条件分支
        v.check(name -> {
            if ("DB_PASSWORD".equals(name)) return "prod-pass-strong";
            if ("INTERNAL_API_KEY".equals(name)) return "prod-key-strong";
            return null;
        });
    }

    @Test
    void 空清单_非dev也通过() {
        RequiredEnvValidator v = validator(Map.of(), "prod");
        v.check(name -> null);  // 没配密钥清单的服务不应被拦
    }

    @Test
    void 未显式指定profile_不跳过校验() {
        // 各服务 yml 不再内置 dev：忘配 profile 的生产部署绝不能默认按 dev 跳过校验，
        // 否则会带着开发默认密钥上线。默认（未指定 profile）就按非 dev 严格校验。
        RequiredEnvValidator v = new RequiredEnvValidator();   // 不 setActiveProfile → 走字段初始值
        v.setSecrets(Map.of("DB_PASSWORD", "123456"));

        assertThatThrownBy(() -> v.check(name -> null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB_PASSWORD");
    }
}
