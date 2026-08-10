package com.example.order.validate.handler;

import com.example.order.validate.OrderValidateContext;
import com.example.order.validate.OrderValidateHandler;
import org.springframework.stereotype.Component;

/**
 * 校验 1：购物车不能为空
 */
@Component
public class CartNotEmptyHandler extends OrderValidateHandler {

    @Override
    protected void doValidate(OrderValidateContext ctx) {
        if (ctx.getCartList() == null || ctx.getCartList().isEmpty()) {
            ctx.addError("购物车记录不存在");
        }
    }
}
