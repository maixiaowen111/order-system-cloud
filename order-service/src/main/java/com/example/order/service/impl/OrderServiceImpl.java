package com.example.order.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.order.dto.CreateOrderDTO;
import com.example.order.entity.Order;
import com.example.order.entity.OrderItem;
import com.example.order.feign.ProductFeignClient;
import com.example.order.feign.StockFeignClient;
import com.example.order.validate.OrderValidateContext;
import com.example.order.validate.OrderValidateHandler;
import com.example.order.entity.EventRecord;
import com.example.order.mapper.CartMapper;
import com.example.order.entity.Cart;
import com.example.order.mapper.EventRecordMapper;
import com.example.order.mapper.OrderItemMapper;
import com.example.order.mapper.OrderMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.order.service.OrderService;
import com.example.order.vo.OrderVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.CollectionUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 订单服务实现（微服务版）
 *
 * 和单体版的关键区别：
 *   ① 扣库存 → 调用 stock-service（OpenFeign），不再直接操作 t_product
 *   ② 查商品信息 → 调用 product-service（OpenFeign）
 *   ③ 分布式锁在 stock-service 内部，order-service 不关心锁
 *   ④ 移除 Cart、EventRecord 逻辑（简化为核心流程）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final CartMapper cartMapper;
    private final StockFeignClient stockFeignClient;
    private final ProductFeignClient productFeignClient;
    private final EventRecordMapper eventRecordMapper;
    private final ObjectMapper objectMapper;
    private final OrderValidateHandler orderValidateChain;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderVO create(CreateOrderDTO dto) {
        Long userId = UserContext.getUserId();

        // 1. 查出购物车
        List<Cart> cartList = cartMapper.selectBatchIds(dto.getCartIds());

        // 2. 责任链校验
        OrderValidateContext ctx = new OrderValidateContext();
        ctx.setCartList(cartList);
        orderValidateChain.validate(ctx);
        if (ctx.hasError()) {
            throw new BusinessException(400, String.join("; ", ctx.getErrors()));
        }

        BigDecimal totalAmount = BigDecimal.ZERO;
        List<OrderItem> orderItems = new ArrayList<>();

        // 2. 逐条处理
        for (Cart cart : cartList) {
            // 2a. 通过 Feign 从 product-service 获取商品信息
            Map<String, Object> productMap = productFeignClient.detail(cart.getProductId());
            Map<String, Object> productData = (Map<String, Object>) productMap.get("data");
            if (productData == null) {
                throw new BusinessException(400, "商品不存在");
            }
            String productName = (String) productData.get("name");
            BigDecimal productPrice = new BigDecimal(productData.get("price").toString());

            // 2b. 通过 Feign 调用 stock-service 扣库存
            Map<String, Object> deductBody = new HashMap<>();
            deductBody.put("productId", cart.getProductId());
            deductBody.put("quantity", cart.getQuantity());
            Map<String, Object> deductResult = stockFeignClient.deduct(deductBody);
            // stock-service 返回 {"code":200, "data":{"price":8999.00}}

            Map<String, Object> deductData = (Map<String, Object>) deductResult.get("data");

            // 2c. 构建订单详情（快照）
            OrderItem item = new OrderItem();
            item.setProductId(cart.getProductId());
            item.setProductName(productName);
            item.setProductPrice(productPrice);
            item.setQuantity(cart.getQuantity());
            BigDecimal itemTotal = productPrice.multiply(BigDecimal.valueOf(cart.getQuantity()));
            item.setTotalPrice(itemTotal);
            orderItems.add(item);

            totalAmount = totalAmount.add(itemTotal);
        }

        // 3. 生成订单号
        String orderNo = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + UUID.randomUUID().toString().substring(0, 6);

        // 4. 保存订单
        Order order = new Order();
        order.setOrderNo(orderNo);
        order.setUserId(userId);
        order.setTotalAmount(totalAmount);
        order.setStatus("WAIT_PAY");
        order.setReceiverName(dto.getReceiverName());
        order.setReceiverPhone(dto.getReceiverPhone());
        order.setReceiverAddress(dto.getReceiverAddress());
        orderMapper.insert(order);

        // 5. 保存订单详情
        for (OrderItem item : orderItems) {
            item.setOrderId(order.getId());
            item.setOrderNo(orderNo);
            orderItemMapper.insert(item);
        }

        // 6. 删除购物车
        cartMapper.deleteBatchIds(dto.getCartIds());

        log.info("订单创建成功，orderNo={}, totalAmount={}", orderNo, totalAmount);

        // 7. 记录事件（Outbox 模式）— 只在本地事务落库，不在这里发 MQ
        //    为什么不在事务里同步发：万一发出去后事务又回滚，消费者就处理了一条
        //    不存在的订单（幻读消息）。落库后由 EventRetryScheduler 独立发布，
        //    事务提交了它才发，天然对齐"订单在库、事件才发"。
        recordOrderEvent(order);

        return buildVO(order, orderItems);
    }

    @Override
    @DS("slave")
    public OrderVO detail(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) throw new BusinessException(404, "订单不存在");
        checkOwner(order);   // 订单含收件人姓名/电话/地址，绝不能给非本人看
        LambdaQueryWrapper<OrderItem> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OrderItem::getOrderId, id);
        return buildVO(order, orderItemMapper.selectList(wrapper));
    }

    @Override
    @DS("slave")
    public List<OrderVO> myOrders() {
        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Order::getUserId, UserContext.getUserId())
               .orderByDesc(Order::getCreateTime);
        return orderMapper.selectList(wrapper).stream().map(o -> {
            LambdaQueryWrapper<OrderItem> iw = new LambdaQueryWrapper<>();
            iw.eq(OrderItem::getOrderId, o.getId());
            return buildVO(o, orderItemMapper.selectList(iw));
        }).collect(Collectors.toList());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void pay(Long orderId) {
        Order order = requireOrder(orderId);
        checkOwner(order);
        // 条件更新：只有 WAIT_PAY 才置 PAID（返回影响行数当闸门）
        // 并发下两个请求同时支付，只有一个命中；另一个拿到 0，说明状态已被改走 → 拦下
        int affected = orderMapper.markPaid(orderId);
        if (affected == 0) {
            throw new BusinessException(400, "订单状态不允许支付，当前：" + order.getStatus());
        }
        log.info("订单支付成功，orderNo={}", order.getOrderNo());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long orderId) {
        Order order = requireOrder(orderId);
        checkOwner(order);
        // 条件更新抢占取消权：只有仍 WAIT_PAY 的才轮到本次取消（防止并发重复取消）
        int affected = orderMapper.markCancelled(orderId);
        if (affected == 0) {
            throw new BusinessException(400, "订单状态不允许取消，当前：" + order.getStatus());
        }

        // 抢到取消权才恢复库存——绝不让两个并发取消各恢复一次
        // （恢复是加操作，重复执行会把库存凭空加回去）
        LambdaQueryWrapper<OrderItem> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OrderItem::getOrderId, orderId);
        for (OrderItem item : orderItemMapper.selectList(wrapper)) {
            Map<String, Object> body = new HashMap<>();
            body.put("productId", item.getProductId());
            body.put("quantity", item.getQuantity());
            stockFeignClient.restore(body);
        }
        log.info("订单已取消，orderNo={}", order.getOrderNo());
    }

    /** 订单不存在 → 404 */
    private Order requireOrder(Long orderId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) throw new BusinessException(404, "订单不存在");
        return order;
    }

    /** 订单归属校验：只有订单主人能操作/查看（订单含收件人信息，绝不能给别人碰） */
    private void checkOwner(Order order) {
        Long current = UserContext.getUserId();
        if (current == null) {
            throw new BusinessException(401, "缺少用户身份");
        }
        if (!current.equals(order.getUserId())) {
            throw new BusinessException(403, "无权访问该订单");
        }
    }

    /**
     * 记录订单创建事件（Outbox：本地事务落库即可，不在这里发 MQ）
     * 后续由 EventRetryScheduler 独立发布器补发：
     *   拿 WAIT 记录 → 条件抢占 → 发 MQ → 标记 SUCCESS。
     * 事件数据和订单同事务落库，绝不丢。
     */
    private void recordOrderEvent(Order order) {
        EventRecord record = new EventRecord();
        record.setOrderNo(order.getOrderNo());
        record.setEventType("ORDER_CREATED");
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("orderNo", order.getOrderNo());
            data.put("userId", order.getUserId());
            data.put("totalAmount", order.getTotalAmount());
            data.put("receiverPhone", order.getReceiverPhone());
            data.put("receiverName", order.getReceiverName());
            record.setEventData(objectMapper.writeValueAsString(data));
        } catch (Exception e) {
            log.error("事件序列化失败", e);
            return;
        }
        record.setStatus("WAIT");
        record.setRetryCount(0);
        record.setMaxRetry(3);
        record.setNextRetryTime(LocalDateTime.now());
        eventRecordMapper.insert(record);
        log.info("订单事件已落库，orderNo={}，等待独立发布器补发", order.getOrderNo());
    }

    private OrderVO buildVO(Order order, List<OrderItem> items) {
        OrderVO vo = new OrderVO();
        vo.setId(order.getId());
        vo.setOrderNo(order.getOrderNo());
        vo.setTotalAmount(order.getTotalAmount());
        vo.setStatus(order.getStatus());
        vo.setReceiverName(order.getReceiverName());
        vo.setReceiverPhone(order.getReceiverPhone());
        vo.setReceiverAddress(order.getReceiverAddress());
        vo.setCreateTime(order.getCreateTime());
        vo.setItems(items.stream().map(i -> {
            OrderVO.OrderItemVO iv = new OrderVO.OrderItemVO();
            iv.setProductId(i.getProductId());
            iv.setProductName(i.getProductName());
            iv.setProductPrice(i.getProductPrice());
            iv.setQuantity(i.getQuantity());
            iv.setTotalPrice(i.getTotalPrice());
            return iv;
        }).collect(Collectors.toList()));
        return vo;
    }
}
