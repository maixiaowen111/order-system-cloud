package com.example.common.interceptor;

import com.example.common.JwtUtil;
import com.example.common.context.UserContext;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

@Slf4j
@Component
public class LoginInterceptor implements HandlerInterceptor {

    /** Redis 可选——没有 Redis 的服务也能用，只是跳过黑名单检查 */
    @Autowired(required = false)
    private RedisTemplate<String, Object> redisTemplate;

    @Override
    public boolean preHandle(HttpServletRequest request,
                             HttpServletResponse response,
                             Object handler) throws Exception {
        String token = request.getHeader("Authorization");

        if (!StringUtils.hasText(token)) {
            sendUnauthorized(response, "请先登录");
            return false;
        }
        if (token.startsWith("Bearer ")) {
            token = token.substring(7);
        }

        try {
            Claims claims = JwtUtil.parse(token);
            Long userId = Long.valueOf(claims.getSubject());
            String username = claims.get("username", String.class);
            String role = claims.get("role", String.class);

            // 黑名单检查（仅当 Redis 可用时）
            if (redisTemplate != null) {
                Long blacklistTime = (Long) redisTemplate.opsForValue()
                        .get(JwtUtil.blacklistKey(userId));
                if (blacklistTime != null && claims.getIssuedAt().getTime() < blacklistTime) {
                    sendUnauthorized(response, "Token已失效，请重新登录");
                    return false;
                }
            }

            UserContext.set(userId, username, role);
            return true;
        } catch (JwtException e) {
            log.warn("Token校验失败：{}", e.getMessage());
            sendUnauthorized(response, "Token无效或已过期");
            return false;
        }
    }

    @Override
    public void afterCompletion(HttpServletRequest request,
                                HttpServletResponse response,
                                Object handler, Exception ex) {
        UserContext.clear();
    }

    private void sendUnauthorized(HttpServletResponse response, String message) throws Exception {
        response.setStatus(401);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":401,\"message\":\"" + message + "\",\"data\":null}");
    }
}
