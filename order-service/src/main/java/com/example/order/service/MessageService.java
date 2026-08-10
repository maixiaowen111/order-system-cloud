package com.example.order.service;

import com.example.order.entity.Message;
import java.util.List;

public interface MessageService {
    /** 查询当前用户的消息 */
    List<Message> myMessages();
}
