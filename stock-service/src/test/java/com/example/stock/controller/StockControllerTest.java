package com.example.stock.controller;

import com.example.common.Result;
import com.example.common.exception.BusinessException;
import com.example.stock.service.StockService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 库存 Controller 参数校验（mock StockService，纯单元测试）：
 *   之前在 Controller 直接用 Long.valueOf / Integer.valueOf 解析——
 *   缺参是 NPE（→500）、"abc" 是 NumberFormatException（→500）、0/负数直接放行。
 *   现在统一收口成 400：缺参/非数字 →「格式错误」，≤0 →「必须为正数」，orderNo 长度 ≤32。
 *   校验不达标，service 一律不被调用。
 */
class StockControllerTest {

    private StockService stockService;
    private StockController controller;

    @BeforeEach
    void setUp() {
        stockService = mock(StockService.class);
        controller = new StockController(stockService);
    }

    /** 构造请求体；传 null 表示缺该参数 */
    private static Map<String, Object> body(String orderNo, Object productId, Object quantity) {
        Map<String, Object> m = new HashMap<>();
        if (orderNo != null) m.put("orderNo", orderNo);
        if (productId != null) m.put("productId", productId);
        if (quantity != null) m.put("quantity", quantity);
        return m;
    }

    private static BusinessException asBiz(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        return (BusinessException) t;
    }

    // ---------- 合法请求：解析后交给 service ----------

    @Test
    void 合法扣减_解析参数_调用service() {
        when(stockService.deduct("NO1", 10L, 2)).thenReturn(new BigDecimal("8999.00"));

        Result<Map<String, Object>> r = controller.deduct(body("NO1", 10L, 2));

        assertThat(r.getCode()).isEqualTo(200);
        verify(stockService).deduct("NO1", 10L, 2);
    }

    @Test
    void 合法恢复_解析参数_调用service() {
        controller.restore(body("NO1", 10L, 2));

        verify(stockService).restore("NO1", 10L, 2);
    }

    // ---------- quantity：缺参/非数字/非正数 ----------

    @Test
    void 缺quantity_400_不碰service() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", 10L, null)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
        verify(stockService, never()).deduct(anyString(), anyLong(), anyInt());
    }

    @Test
    void quantity非数字_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", 10L, "abc")));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
        verify(stockService, never()).deduct(anyString(), anyLong(), anyInt());
    }

    @Test
    void quantity为0_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", 10L, 0)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    @Test
    void quantity为负_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", 10L, -1)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    // ---------- productId：缺参/非数字/非正数 ----------

    @Test
    void 缺productId_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", null, 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    @Test
    void productId非数字_400() {
        Throwable t = catchThrowable(() -> controller.restore(body("NO1", "abc", 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
        verify(stockService, never()).restore(anyString(), anyLong(), anyInt());
    }

    @Test
    void productId为0_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("NO1", 0L, 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    // ---------- orderNo：缺失/空白/超长 ----------

    @Test
    void 缺orderNo_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body(null, 10L, 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    @Test
    void 空白orderNo_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("   ", 10L, 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
    }

    @Test
    void 超长orderNo_400() {
        Throwable t = catchThrowable(() -> controller.deduct(body("N".repeat(33), 10L, 2)));

        assertThat(asBiz(t).getCode()).isEqualTo(400);
        verify(stockService, never()).deduct(anyString(), anyLong(), anyInt());
    }

    @Test
    void 恰好32位orderNo_放行() {
        when(stockService.deduct(anyString(), anyLong(), anyInt())).thenReturn(new BigDecimal("1"));

        Result<Map<String, Object>> r = controller.deduct(body("N".repeat(32), 10L, 2));

        assertThat(r.getCode()).isEqualTo(200);
    }
}
