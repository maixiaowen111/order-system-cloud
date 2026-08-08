package com.example.user.vo;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class UserVO {
    private Long id;
    private String username;
    private String phone;
    private String role;
    private Integer status;
    private LocalDateTime createTime;
    /** 仅登录接口返回 */
    private String token;
}
