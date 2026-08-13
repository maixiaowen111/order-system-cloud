package com.example.order.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.common.context.UserContext;
import com.example.order.entity.Message;
import com.example.order.mapper.MessageMapper;
import com.example.order.service.MessageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@RequiredArgsConstructor
public class MessageServiceImpl implements MessageService {

    private final MessageMapper messageMapper;

    @Override
    @DS("slave")
    public List<Message> myMessages() {
        LambdaQueryWrapper<Message> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Message::getUserId, UserContext.getUserId())
               .orderByDesc(Message::getCreateTime)
               .last("LIMIT 50");
        return messageMapper.selectList(wrapper);
    }
}
