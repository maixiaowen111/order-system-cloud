package com.example.product.config;

import com.example.common.interceptor.LoginInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.regex.Pattern;

/**
 * 商品服务鉴权拦截器 —— /api/product/** 的唯一入口。
 *
 * 为什么不能继续用 addPathPatterns/excludePathPatterns：
 *   Spring 的路径匹配只认 URL，不认 HTTP 方法。以前想用 /api/product/* 放行
 *   "GET /{id} 公开详情"，可 PUT /{id} 也满足 /api/product/*，于是编辑接口
 *   要么没进 LoginInterceptor（UserContext 空 → 403）、要么方法一换就放行错，
 *   路径清单根本表达不了"GET 公开、PUT 要鉴权"。
 *
 * 这里把"哪些公开、哪些要登录"的判断从"路径"提升到"方法 + 路径"：
 *   - GET /api/product/page        → 直接放行（公开）
 *   - GET /api/product/{数字id}    → 直接放行（公开详情）
 *   - 其余所有请求                  → 委托 LoginInterceptor 校验 Token：
 *                                     有效则填充 UserContext，无效则 401
 * afterCompletion 委托 LoginInterceptor 清理 UserContext（ThreadLocal 防串号/泄漏）。
 */
@Component
public class ProductAuthInterceptor implements HandlerInterceptor {

    private static final String PUBLIC_PAGE_PATH = "/api/product/page";
    /** 公开详情：GET /api/product/{数字id}，如 /api/product/1 */
    private static final Pattern PUBLIC_ID_PATH = Pattern.compile("^/api/product/\\d+$");

    private final LoginInterceptor loginInterceptor;

    public ProductAuthInterceptor(LoginInterceptor loginInterceptor) {
        this.loginInterceptor = loginInterceptor;
    }

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        // 公开 GET：不需要 Token，也不填充 UserContext
        if ("GET".equalsIgnoreCase(request.getMethod()) && isPublicPath(request.getRequestURI())) {
            return true;
        }
        // 其余全部走登录校验
        return loginInterceptor.preHandle(request, response, handler);
    }

    @Override
    public void afterCompletion(HttpServletRequest request,
                                HttpServletResponse response,
                                Object handler, Exception ex) {
        loginInterceptor.afterCompletion(request, response, handler, ex);
    }

    private boolean isPublicPath(String uri) {
        return PUBLIC_PAGE_PATH.equals(uri) || PUBLIC_ID_PATH.matcher(uri).matches();
    }
}
