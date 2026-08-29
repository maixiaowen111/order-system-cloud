package com.example.product.config;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.common.JwtUtil;
import com.example.common.context.UserContext;
import com.example.common.exception.GlobalExceptionHandler;
import com.example.common.interceptor.LoginInterceptor;
import com.example.product.controller.ProductController;
import com.example.product.service.ProductService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 商品鉴权修复的验证（standalone MockMvc）：
 * 真 ProductController + 真 ProductAuthInterceptor + 真 LoginInterceptor，
 * 只有 ProductService 是 mock —— 不连数据库/Redis/Nacos，空机器能跑绿。
 *
 * 覆盖要求点：
 *   - 公开 GET（/page、/{id}）无 Token 成功
 *   - PUT /api/product/{id} 无 Token → 401（LoginInterceptor 拦下）
 *   - PUT /api/product/{id} 普通用户 Token → 403（Controller 的 isAdmin 校验）
 *   - PUT /api/product/{id} 管理员 Token → 成功（UserContext 已被填充）
 *   - 请求结束后 UserContext 清理干净（afterCompletion）
 */
class ProductAuthInterceptorTest {

    private static final String ADMIN_TOKEN = "Bearer " + JwtUtil.generate(1L, "admin", "ADMIN");
    private static final String USER_TOKEN = "Bearer " + JwtUtil.generate(2L, "user", "USER");
    /** 合法商品体：让 @Validated 校验通过，才能测到鉴权本身 */
    private static final String VALID_BODY = "{\"name\":\"测试商品\",\"price\":100,\"stock\":10}";

    private final ProductService productService = mock(ProductService.class);

    private final MockMvc mockMvc = MockMvcBuilders
            .standaloneSetup(new ProductController(productService))
            .addInterceptors(new ProductAuthInterceptor(new LoginInterceptor()))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @AfterEach
    void clearUserContext() {
        UserContext.clear();
    }

    @Test
    void publicProductPageNeedsNoToken() throws Exception {
        when(productService.page(1, 10, null)).thenReturn(new Page<>());

        mockMvc.perform(get("/api/product/page"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void publicProductDetailNeedsNoToken() throws Exception {
        mockMvc.perform(get("/api/product/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void editWithoutTokenReturns401() throws Exception {
        mockMvc.perform(put("/api/product/1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value(401));
    }

    @Test
    void editWithNormalUserTokenReturns403() throws Exception {
        // LoginInterceptor 放行（token 有效）→ UserContext 角色 = USER → Controller isAdmin() 抛 403
        // 注意：BusinessException 由全局处理器转成 body 里 code=403（HTTP 仍 200）
        mockMvc.perform(put("/api/product/1")
                        .header("Authorization", USER_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void editWithAdminTokenSucceeds() throws Exception {
        // 修复前：PUT /{id} 不在 addPathPatterns 里，LoginInterceptor 不跑 → UserContext 空 → 管理员也 403
        // 修复后：ProductAuthInterceptor 委托 LoginInterceptor，管理员角色进 UserContext → 放行到 service
        mockMvc.perform(put("/api/product/1")
                        .header("Authorization", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
    }

    @Test
    void userContextIsClearedAfterRequest() throws Exception {
        mockMvc.perform(put("/api/product/1")
                        .header("Authorization", ADMIN_TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(VALID_BODY))
                .andExpect(status().isOk());

        // afterCompletion 已执行 → ThreadLocal 必须清空，否则下一个请求会串号/泄漏
        assertThat(UserContext.getUserId()).isNull();
        assertThat(UserContext.isAdmin()).isFalse();
    }
}
