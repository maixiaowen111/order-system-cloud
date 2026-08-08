package com.example.user.service;

import com.example.user.dto.LoginDTO;
import com.example.user.dto.RegisterDTO;
import com.example.user.vo.UserVO;

public interface UserService {
    UserVO register(RegisterDTO dto);
    UserVO login(LoginDTO dto);
    void logout(Long userId);
}
