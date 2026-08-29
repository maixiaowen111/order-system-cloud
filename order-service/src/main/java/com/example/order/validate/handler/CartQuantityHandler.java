package com.example.order.validate.handler;

import com.example.order.entity.Cart;
import com.example.order.validate.OrderValidateContext;
import com.example.order.validate.OrderValidateHandler;
import org.springframework.stereotype.Component;

/**
 * 校验 2：购物车商品数量合法性（1 ~ 999）。
 *
 * 加购/改购时已校验过数量，这里下单前再兜底一遍——数据可能被绕过校验直接写进库
 * （非法 SQL/接口直调），尤其防负数进入库存公式 stock - quantity 让库存反向 +5。
 */
@Component
public class CartQuantityHandler extends OrderValidateHandler {

    private static final int MAX_QUANTITY = 999;

    @Override
    protected void doValidate(OrderValidateContext ctx) {
        for (Cart cart : ctx.getCartList()) {
            Integer quantity = cart.getQuantity();
            if (quantity == null || quantity < 1 || quantity > MAX_QUANTITY) {
                ctx.addError("购物车商品[" + cart.getProductId() + "]数量非法，请调整后重新下单");
            }
        }
    }
}
