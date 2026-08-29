package com.example.order.validate.handler;

import com.example.order.entity.Cart;
import com.example.order.validate.OrderValidateContext;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 购物车数量校验 Handler：数量必须落在 [1,999]。
 * 加购/改购时已校验，这里是下单前责任链里的兜底——尤其防负数进入库存公式
 * stock - quantity 反向加库存（quantity=-5 让库存 +5）。
 */
class CartQuantityHandlerTest {

    private final CartQuantityHandler handler = new CartQuantityHandler();

    private static Cart cartOf(int quantity) {
        Cart c = new Cart();
        c.setProductId(10L);
        c.setQuantity(quantity);
        return c;
    }

    private OrderValidateContext ctxOf(Cart... carts) {
        OrderValidateContext ctx = new OrderValidateContext();
        ctx.setCartList(List.of(carts));
        return ctx;
    }

    @Test
    void 数量合法_边界1和999_不报错() {
        OrderValidateContext ctx = ctxOf(cartOf(1), cartOf(999));
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isFalse();
    }

    @Test
    void 数量0_报错() {
        OrderValidateContext ctx = ctxOf(cartOf(0));
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isTrue();
        assertThat(ctx.getErrors().get(0)).contains("数量非法");
    }

    @Test
    void 数量负数_报错() {
        OrderValidateContext ctx = ctxOf(cartOf(-5));
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isTrue();
        assertThat(ctx.getErrors().get(0)).contains("数量非法");
    }

    @Test
    void 数量超上限_报错() {
        OrderValidateContext ctx = ctxOf(cartOf(1000));
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isTrue();
        assertThat(ctx.getErrors().get(0)).contains("数量非法");
    }

    @Test
    void 数量为空_报错() {
        OrderValidateContext ctx = ctxOf(cartOf(-1));
        ctx.getCartList().get(0).setQuantity(null);
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isTrue();
    }

    @Test
    void 多个非法项_错误都收集_不中途抛异常() {
        OrderValidateContext ctx = ctxOf(cartOf(-5), cartOf(2), cartOf(1000));
        handler.doValidate(ctx);
        assertThat(ctx.hasError()).isTrue();
        // 收集完一起返回，给用户完整提示（不是遇到一个就抛）
        assertThat(ctx.getErrors()).hasSize(2);
    }
}
