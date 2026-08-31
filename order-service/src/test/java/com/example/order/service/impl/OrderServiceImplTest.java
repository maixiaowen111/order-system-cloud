package com.example.order.service.impl;

import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.common.util.SnowflakeIdGenerator;
import com.example.order.dto.CreateOrderDTO;
import com.example.order.entity.Cart;
import com.example.order.entity.Order;
import com.example.order.entity.OrderItem;
import com.example.order.feign.ProductFeignClient;
import com.example.order.feign.StockFeignClient;
import com.example.order.mapper.CartMapper;
import com.example.order.mapper.EventRecordMapper;
import com.example.order.mapper.OrderItemMapper;
import com.example.order.mapper.OrderMapper;
import com.example.order.validate.OrderValidateHandler;
import com.example.order.validate.handler.CartNotEmptyHandler;
import com.example.order.validate.handler.CartQuantityHandler;
import com.example.order.validate.handler.ProductStatusHandler;
import com.example.order.vo.OrderVO;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 微服务订单的归属校验 + 状态条件更新 + 分布式一致性（mock mapper，不碰真库）：
 *   归属：订单含收件人信息，detail/pay/cancel 都只能动自己的订单（403）
 *   并发：支付/取消用条件更新（markPaid/markCancelled 影响行数当闸门）
 *   一致性（本次新增）：
 *     · cancel 不再同步远程还库存，而是写 STOCK_RESTORE 的 Outbox 事件，交给调度器补发
 *     · create 扣库存成功后本地落库失败 → 补偿恢复已扣库存（带幂等键）
 */
class OrderServiceImplTest {

    private OrderMapper orderMapper;
    private OrderItemMapper orderItemMapper;
    private CartMapper cartMapper;
    private StockFeignClient stockFeignClient;
    private ProductFeignClient productFeignClient;
    private EventRecordMapper eventRecordMapper;
    private OrderValidateHandler orderValidateChain;
    private CompensationService compensationService;
    private OrderServiceImpl service;

    @BeforeEach
    void setUp() {
        orderMapper = mock(OrderMapper.class);
        orderItemMapper = mock(OrderItemMapper.class);
        cartMapper = mock(CartMapper.class);
        stockFeignClient = mock(StockFeignClient.class);
        productFeignClient = mock(ProductFeignClient.class);
        eventRecordMapper = mock(EventRecordMapper.class);
        orderValidateChain = mock(OrderValidateHandler.class);
        compensationService = mock(CompensationService.class);

        service = serviceWith(new ObjectMapper());
    }

    /** 用指定 ObjectMapper 构造 service（序列化失败的用例注入坏 mapper） */
    private OrderServiceImpl serviceWith(ObjectMapper om) {
        return new OrderServiceImpl(orderMapper, orderItemMapper, cartMapper,
                stockFeignClient, productFeignClient, eventRecordMapper,
                om, orderValidateChain, compensationService, new SnowflakeIdGenerator(1));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /** 订单属于用户 5 */
    private static Order orderOf5(Long id, String status) {
        Order o = new Order();
        o.setId(id);
        o.setUserId(5L);
        o.setOrderNo("NO" + id);
        o.setStatus(status);
        o.setTotalAmount(new BigDecimal("1999.00"));
        return o;
    }

    // ---------- 归属校验：只能动自己的订单 ----------

    @Test
    void 不是订单主人_查详情403() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "PAID"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.detail(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderItemMapper, never()).selectList(any());
    }

    @Test
    void 不是订单主人_支付403() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.pay(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderMapper, never()).markPaid(any());
    }

    @Test
    void 不是订单主人_取消403_不碰状态() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(99L, "b", "USER");

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(orderMapper, never()).markCancelled(any());
    }

    @Test
    void 无用户上下文_取消401() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        // 不设置 UserContext → 内部校验兜底

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(401);
    }

    // ---------- 并发：条件更新防重复操作 ----------

    @Test
    void 并发支付_条件更新0行_拦下() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        // 另一个并发请求已抢先支付（状态已不是 WAIT_PAY）→ 本次影响行数=0
        when(orderMapper.markPaid(1L)).thenReturn(0);

        Throwable t = catchThrowable(() -> service.pay(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不允许支付");
    }

    @Test
    void 并发取消_条件更新0行_拦下且不安排恢复() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        // 另一个并发请求已抢先取消 → 本次 markCancelled 影响 0 行
        when(orderMapper.markCancelled(1L)).thenReturn(0);

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不允许取消");
        // 关键：没抢到取消权，绝不能安排恢复（否则两个取消各恢复一次，库存被凭空加回去）
        verify(eventRecordMapper, never()).insert(any());
    }

    @Test
    void 支付成功_条件更新命中() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        when(orderMapper.markPaid(1L)).thenReturn(1);

        service.pay(1L);

        verify(orderMapper).markPaid(1L);
    }

    @Test
    void 取消成功_抢到取消权_写STOCK_RESTORE事件_不同步远程还库存() {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        when(orderMapper.markCancelled(1L)).thenReturn(1);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));

        service.cancel(1L);

        verify(orderMapper).markCancelled(1L);
        // 远程还库存不在本地事务里同步做（超时会把取消一起拖垮）——落 Outbox 事件给调度器
        verify(stockFeignClient, never()).restore(any());
        verify(eventRecordMapper).insert(argThat(rec ->
                "STOCK_RESTORE".equals(rec.getEventType())
                        && rec.getEventData() != null
                        && rec.getEventData().contains("10")   // 明细里带 productId
                        && rec.getEventData().contains("2"))); // 明细里带数量
    }

    @Test
    void 订单不存在_取消404() {
        when(orderMapper.selectById(1L)).thenReturn(null);
        UserContext.set(5L, "a", "USER");

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(((BusinessException) t).getCode()).isEqualTo(404);
    }

    // ---------- 一致性：create 扣库存成功但本地落库失败 → 补偿 ----------

    @Test
    void 下单本地落库失败_补偿恢复已扣库存() {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any())).thenThrow(new RuntimeException("数据库写入失败"));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isNotNull();
        // 远程已扣的库存必须补偿还回去：带幂等键 orderNo + 商品 + 数量
        verify(stockFeignClient).restore(argThat(body ->
                body.get("orderNo") != null
                        && Long.valueOf(10L).equals(body.get("productId"))
                        && Integer.valueOf(2).equals(body.get("quantity"))));
    }

    @Test
    void 下单库存不足_不补偿已失败项_补偿此前成功项() {
        Cart ok = new Cart();
        ok.setId(1L);
        ok.setUserId(5L);
        ok.setProductId(10L);
        ok.setQuantity(1);
        Cart bad = new Cart();
        bad.setId(2L);
        bad.setUserId(5L);
        bad.setProductId(20L);
        bad.setQuantity(1);
        when(cartMapper.selectList(any())).thenReturn(List.of(ok, bad));
        // 商品 10 扣成功；商品 20 库存不足（扣减抛业务异常）
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(productFeignClient.detail(20L))
                .thenReturn(Map.of("data", Map.of("name", "平板", "price", "3999.00")));
        // argThat 要 null 安全：Mockito 在第二次 when 时用 deduct(null) 占位调用去匹配已注册的 stub
        when(stockFeignClient.deduct(argThat(b -> b != null && Long.valueOf(10L).equals(b.get("productId")))))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(stockFeignClient.deduct(argThat(b -> b != null && Long.valueOf(20L).equals(b.get("productId")))))
                .thenThrow(new BusinessException(400, "库存不足"));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L, 2L));

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(((BusinessException) t).getMessage()).contains("库存不足");
        // 补偿只覆盖"已成功扣减"的商品 10；商品 20 根本没扣到，绝不能补偿加回去
        verify(stockFeignClient).restore(argThat(body ->
                Long.valueOf(10L).equals(body.get("productId"))));
        verify(stockFeignClient, never()).restore(argThat(body ->
                Long.valueOf(20L).equals(body.get("productId"))));
    }

    @Test
    void 同步补偿恢复库存失败_进持久化补偿任务_不静默丢() {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any())).thenThrow(new RuntimeException("数据库写入失败"));
        // 补偿的同步恢复也失败（下游暂时不可用）
        when(stockFeignClient.restore(any())).thenThrow(new RuntimeException("restore timeout"));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isNotNull();
        // 补偿失败不能只打印日志：进持久化补偿任务（独立事务落 STOCK_COMPENSATE 事件，
        // 调度器自动重试，带幂等键），绝不静默丢补偿
        verify(compensationService).enqueueRestore(anyString(), eq(10L), eq(2));
    }

    @Test
    void 下单事件序列化失败_抛异常回滚_不留无事件的订单() throws Exception {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        // 落库全部成功，只有 Outbox 事件序列化失败 → 必须抛异常回滚
        when(orderMapper.insert(any())).thenReturn(1);
        UserContext.set(5L, "a", "USER");

        ObjectMapper failing = mock(ObjectMapper.class);
        // doThrow/doReturn 语法：stub 时不触发方法调用，避免 any() 占位调用打到第一条 thenThrow。
        // 注册顺序：any() 在前、LinkedHashMap 在后 → 指纹序列化（LinkedHashMap）命中后者返回 {}，
        // 事件序列化（HashMap）只命中前者抛异常——测的确实是"事件序列化失败"这条路径。
        doThrow(new RuntimeException("boom")).when(failing).writeValueAsString(any());
        doReturn("{}").when(failing).writeValueAsString(any(LinkedHashMap.class));
        service = serviceWith(failing);

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(IllegalStateException.class);
        // 事件没落库，异常上抛 → 真实事务里订单一起回滚，绝不出现"订单提交了、事件没有"
        verify(eventRecordMapper, never()).insert(any());
        // 已扣的库存仍要补偿还回去（补偿跑在 catch 里、抛异常前）
        verify(stockFeignClient).restore(any());
    }

    @Test
    void 取消事件序列化失败_抛异常回滚_取消不生效() throws Exception {
        when(orderMapper.selectById(1L)).thenReturn(orderOf5(1L, "WAIT_PAY"));
        UserContext.set(5L, "a", "USER");
        when(orderMapper.markCancelled(1L)).thenReturn(1);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));

        ObjectMapper failing = mock(ObjectMapper.class);
        when(failing.writeValueAsString(any())).thenThrow(new RuntimeException("boom"));
        service = serviceWith(failing);

        Throwable t = catchThrowable(() -> service.cancel(1L));

        assertThat(t).isInstanceOf(IllegalStateException.class);
        // 事件没落库、异常上抛 → 真实事务回滚 markCancelled，订单留在 WAIT_PAY
        // （宁可取消不生效让用户重试，也绝不能让"订单已取消、库存恢复事件没有"）
        verify(eventRecordMapper, never()).insert(any());
        verify(stockFeignClient, never()).restore(any());
    }

    // ---------- 幂等下单：clientRequestId 防网络重试重复下单 ----------

    @Test
    void 带幂等键重复请求_回放已有订单_不扣库存不删购物车() {
        Order existing = orderOf5(1L, "PAID");   // orderNo="NO1"
        when(orderMapper.selectOne(any())).thenReturn(existing);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setClientRequestId("req-123");

        OrderVO vo = service.create(dto);

        assertThat(vo.getOrderNo()).isEqualTo("NO1");   // 回放已有订单，不是新单号
        // 关键：幂等命中绝不再碰库存、不删购物车、不再落库
        verify(stockFeignClient, never()).deduct(any());
        verify(cartMapper, never()).deleteBatchIds(any());
        verify(orderMapper, never()).insert(any());
    }

    @Test
    void 幂等回放_不是本人订单_403() {
        when(orderMapper.selectOne(any())).thenReturn(orderOf5(1L, "PAID"));   // 订单属用户 5
        UserContext.set(99L, "b", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setClientRequestId("req-123");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(stockFeignClient, never()).deduct(any());
    }

    @Test
    void 带幂等键_不同收货信息_400参数冲突() {
        Order existing = orderOf5(1L, "PAID");   // 已有订单收货人=张小明
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        when(orderItemMapper.selectList(any())).thenReturn(List.of());
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("李四");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");
        dto.setClientRequestId("req-123");

        Throwable t = catchThrowable(() -> service.create(dto));

        // 同键不同内容：绝不静默回放，直接 400 参数冲突，且不碰库存
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("收货人不一致");
        verify(stockFeignClient, never()).deduct(any());
    }

    @Test
    void 带幂等键_不同商品_400参数冲突() {
        Order existing = orderOf5(1L, "PAID");
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));   // 已有订单：商品10×2
        Cart cart = new Cart();
        cart.setId(2L);
        cart.setProductId(11L);
        cart.setQuantity(1);
        when(cartMapper.selectBatchIds(List.of(2L))).thenReturn(List.of(cart));   // 新请求：商品11×1
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(2L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");
        dto.setClientRequestId("req-123");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("商品不一致");
        verify(stockFeignClient, never()).deduct(any());
    }

    @Test
    void 带幂等键正常下单_落库带该键() {
        when(orderMapper.selectOne(any())).thenReturn(null);   // 幂等键没命中 → 走正常下单
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any())).thenReturn(1);
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setClientRequestId("req-123");

        service.create(dto);

        verify(orderMapper).insert(argThat(o -> "req-123".equals(o.getClientRequestId())));
    }

    @Test
    void 并发同幂等键_撞唯一键_补偿已扣库存并上抛_输家不落单() {
        // 两个同 clientRequestId 请求同时越过预检查（都 selectOne 不到）→ 各自远程扣库存 →
        // 一个 insert 命中 uk_client_request_id，另一个撞唯一键抛 DuplicateKeyException。
        // 唯一键是最终闸门：输家整个事务回滚，赢家唯一的订单留下。
        when(orderMapper.selectOne(any())).thenReturn(null);
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any()))
                .thenThrow(new DuplicateKeyException("Duplicate entry 'req-dup'"));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setClientRequestId("req-dup");

        Throwable t = catchThrowable(() -> service.create(dto));

        // 异常上抛（本地事务回滚，订单不落库），唯一键是最终闸门
        assertThat(t).isInstanceOf(DuplicateKeyException.class);
        // 输家自己远程已扣的库存必须补偿还回去——唯一订单是赢家的，绝不能留两份扣减
        verify(stockFeignClient).restore(argThat(body ->
                body.get("orderNo") != null
                        && Long.valueOf(10L).equals(body.get("productId"))
                        && Integer.valueOf(2).equals(body.get("quantity"))));
        // 输家没落库：客户端拿同 key 重试时，预检查会命中赢家的订单回放
        verify(orderMapper, never()).updateById(any());
    }

    // ---------- 下单购物车越权：cartId 必须全部属于当前用户 ----------

    @Test
    void 下单_购物车属于别人_403_不扣远程库存不落单() {
        // 用户 5 下单，但 cartId=1 属于别人 → 按 userId 过滤后查不到 → 403
        when(cartMapper.selectList(any())).thenReturn(List.of());
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        // 越权直接拦下：不扣远程库存、不落单、不删任何购物车
        verify(stockFeignClient, never()).deduct(any());
        verify(orderMapper, never()).insert(any());
        verify(cartMapper, never()).deleteBatchIds(any());
    }

    @Test
    void 下单_混合自己与别人的购物车_403() {
        // 用户 5 请求 [1,2]：1 是自己的，2 是别人的 → 按 userId 过滤只查到 1 条 → 403
        Cart mine = new Cart();
        mine.setId(1L);
        mine.setUserId(5L);
        mine.setProductId(10L);
        mine.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(mine));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L, 2L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        // 绝不拿"属于自己的那部分"继续下单
        verify(stockFeignClient, never()).deduct(any());
        verify(orderMapper, never()).insert(any());
        verify(cartMapper, never()).deleteBatchIds(any());
    }

    @Test
    void 下单_购物车id不存在_403() {
        when(cartMapper.selectList(any())).thenReturn(List.of());
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(999L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(403);
        verify(stockFeignClient, never()).deduct(any());
        verify(orderMapper, never()).insert(any());
        verify(cartMapper, never()).deleteBatchIds(any());
    }

    // ---------- 下单数量二次校验：非法数量被责任链拦下，绝不进库存公式 ----------

    @Test
    void 下单_购物车数量负数_责任链拦下_不扣库存不落单() {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(-5);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        // 组装真实责任链：cartNotEmpty → cartQuantity → productStatus（productStatus 用 mock Feign）
        CartNotEmptyHandler h1 = new CartNotEmptyHandler();
        CartQuantityHandler h2 = new CartQuantityHandler();
        ProductStatusHandler h3 = new ProductStatusHandler(productFeignClient);
        h1.setNext(h2).setNext(h3);
        service = new OrderServiceImpl(orderMapper, orderItemMapper, cartMapper,
                stockFeignClient, productFeignClient, eventRecordMapper,
                new ObjectMapper(), h1, compensationService, new SnowflakeIdGenerator(1));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        // 数量非法在扣远程库存之前被责任链拦下
        verify(stockFeignClient, never()).deduct(any());
        verify(orderMapper, never()).insert(any());
    }

    @Test
    void 下单_购物车数量超上限_责任链拦下() {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(1000);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        CartNotEmptyHandler h1 = new CartNotEmptyHandler();
        CartQuantityHandler h2 = new CartQuantityHandler();
        ProductStatusHandler h3 = new ProductStatusHandler(productFeignClient);
        h1.setNext(h2).setNext(h3);
        service = new OrderServiceImpl(orderMapper, orderItemMapper, cartMapper,
                stockFeignClient, productFeignClient, eventRecordMapper,
                new ObjectMapper(), h1, compensationService, new SnowflakeIdGenerator(1));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        verify(stockFeignClient, never()).deduct(any());
    }

    // ---------- 请求指纹：同键比对不依赖购物车是否还在 ----------

    @Test
    void 下单成功_落库带请求指纹() {
        when(orderMapper.selectOne(any())).thenReturn(null);
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any())).thenReturn(1);
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");

        service.create(dto);

        verify(orderMapper).insert(argThat(o ->
                o.getRequestFingerprint() != null
                        && o.getRequestFingerprint().contains("\"receiverName\":\"张小明\"")
                        && o.getRequestFingerprint().contains("\"items\":\"10:2\"")));
    }

    @Test
    void 同幂等键_指纹一致_回放() {
        Order existing = orderOf5(1L, "PAID");
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海市浦东新区张江高科技园区");
        existing.setRequestFingerprint("{\"receiverName\":\"张小明\",\"receiverPhone\":\"13800138000\",\"receiverAddress\":\"上海市浦东新区张江高科技园区\",\"items\":\"10:2\"}");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectBatchIds(List.of(1L))).thenReturn(List.of(cart));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海市浦东新区张江高科技园区");
        dto.setClientRequestId("req-123");

        OrderVO vo = service.create(dto);

        assertThat(vo.getOrderNo()).isEqualTo("NO1");
    }

    @Test
    void 同幂等键_指纹不同_换商品_400() {
        Order existing = orderOf5(1L, "PAID");
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海");
        existing.setRequestFingerprint("{\"receiverName\":\"张小明\",\"receiverPhone\":\"13800138000\",\"receiverAddress\":\"上海\",\"items\":\"10:2\"}");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        Cart cart = new Cart();
        cart.setId(2L);
        cart.setProductId(11L);
        cart.setQuantity(1);
        when(cartMapper.selectBatchIds(List.of(2L))).thenReturn(List.of(cart));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(2L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");
        dto.setClientRequestId("req-123");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不同的下单内容");
    }

    @Test
    void 同幂等键_指纹不同_换数量_400() {
        Order existing = orderOf5(1L, "PAID");
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海");
        existing.setRequestFingerprint("{\"receiverName\":\"张小明\",\"receiverPhone\":\"13800138000\",\"receiverAddress\":\"上海\",\"items\":\"10:2\"}");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setProductId(10L);
        cart.setQuantity(3);   // 同商品但数量从 2 变 3
        when(cartMapper.selectBatchIds(List.of(1L))).thenReturn(List.of(cart));
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");
        dto.setClientRequestId("req-123");

        Throwable t = catchThrowable(() -> service.create(dto));

        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getCode()).isEqualTo(400);
        assertThat(((BusinessException) t).getMessage()).contains("不同的下单内容");
    }

    @Test
    void 同幂等键_首次下单后购物车已删_重试正常回放() {
        // 首次下单成功后购物车已被删，重试查不到购物车——指纹是创建时落库的不可变快照，
        // 即使购物车没了也不影响内容一致性判断（收货信息对得上 + 有指纹即可放行）。
        Order existing = orderOf5(1L, "PAID");
        existing.setReceiverName("张小明");
        existing.setReceiverPhone("13800138000");
        existing.setReceiverAddress("上海");
        existing.setRequestFingerprint("{\"receiverName\":\"张小明\",\"receiverPhone\":\"13800138000\",\"receiverAddress\":\"上海\",\"items\":\"10:2\"}");
        when(orderMapper.selectOne(any())).thenReturn(existing);
        OrderItem item = new OrderItem();
        item.setProductId(10L);
        item.setQuantity(2);
        when(orderItemMapper.selectList(any())).thenReturn(List.of(item));
        when(cartMapper.selectBatchIds(List.of(1L))).thenReturn(List.of());   // 购物车已删
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));
        dto.setReceiverName("张小明");
        dto.setReceiverPhone("13800138000");
        dto.setReceiverAddress("上海");
        dto.setClientRequestId("req-123");

        OrderVO vo = service.create(dto);

        assertThat(vo.getOrderNo()).isEqualTo("NO1");
        verify(stockFeignClient, never()).deduct(any());
        verify(orderMapper, never()).insert(any());
    }

    @Test
    void 正常下单_订单号是带基因的雪花号_可反推分片() {
        Cart cart = new Cart();
        cart.setId(1L);
        cart.setUserId(5L);
        cart.setProductId(10L);
        cart.setQuantity(2);
        when(cartMapper.selectList(any())).thenReturn(List.of(cart));
        when(productFeignClient.detail(10L))
                .thenReturn(Map.of("data", Map.of("name", "手机", "price", "8999.00")));
        when(stockFeignClient.deduct(any()))
                .thenReturn(Map.of("data", Map.of("price", new BigDecimal("8999.00"))));
        when(orderMapper.insert(any())).thenReturn(1);
        UserContext.set(5L, "a", "USER");

        CreateOrderDTO dto = new CreateOrderDTO();
        dto.setCartIds(List.of(1L));

        service.create(dto);

        // 订单号 = 雪花 + 基因：纯数字，低 8 位是 userId(5) 推导的分片号（5 & 0xFF = 5）。
        // 拿到单号反推分片直接路由，将来分库分表不用广播查询。
        verify(orderMapper).insert(argThat(o -> {
            String no = o.getOrderNo();
            try {
                return no != null
                        && no.matches("\\d{1,19}")
                        && SnowflakeIdGenerator.shardOf(Long.parseLong(no)) == 5L % SnowflakeIdGenerator.SHARD_COUNT;
            } catch (NumberFormatException e) {
                return false;
            }
        }));
    }
}
