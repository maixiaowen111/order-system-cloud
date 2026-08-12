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
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.order.service.OrderService;
import com.example.order.vo.OrderVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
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
    private final RocketMQTemplate rocketMQTemplate;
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

        // 7. 发 MQ 消息 — 异步处理积分/短信/通知
        sendOrderEvent(order);

        return buildVO(order, orderItems);
    }

    @Override
    @DS("slave")
    public OrderVO detail(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) throw new BusinessException(404, "订单不存在");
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
        Order order = validateOrder(orderId, "WAIT_PAY");
        order.setStatus("PAID");
        orderMapper.updateById(order);
        log.info("订单支付成功，orderNo={}", order.getOrderNo());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void cancel(Long orderId) {
        Order order = validateOrder(orderId, "WAIT_PAY");

        // 恢复库存：通过 Feign 调用 stock-service
        LambdaQueryWrapper<OrderItem> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OrderItem::getOrderId, orderId);
        for (OrderItem item : orderItemMapper.selectList(wrapper)) {
            Map<String, Object> body = new HashMap<>();
            body.put("productId", item.getProductId());
            body.put("quantity", item.getQuantity());
            stockFeignClient.restore(body);
        }

        order.setStatus("CANCELLED");
        orderMapper.updateById(order);
        log.info("订单已取消，orderNo={}", order.getOrderNo());
    }

    private Order validateOrder(Long orderId, String expectedStatus) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) throw new BusinessException(404, "订单不存在");
        if (!expectedStatus.equals(order.getStatus())) {
            throw new BusinessException(400, "订单状态不允许此操作，当前：" + order.getStatus());
        }
        return order;
    }

    /** 发送订单创建事件到 MQ — 先落库再发送，保证不丢 */
    private void sendOrderEvent(Order order) {
        // 1. 先落库（和订单同事务，不会丢）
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

        // 2. 尝试发 MQ
        try {
            Map<String, Object> payload = objectMapper.readValue(
                    record.getEventData(), new TypeReference<Map<String, Object>>() {});
            Message<Map<String, Object>> message = MessageBuilder
                    .withPayload(payload)
                    .setHeader("KEYS", order.getOrderNo())
                    .build();
            rocketMQTemplate.syncSend("ORDER_TOPIC", message, 3000);
            // 发送成功 → 标记完成
            record.setStatus("SUCCESS");
            eventRecordMapper.updateById(record);
            log.info("MQ消息发送成功，orderNo={}", order.getOrderNo());
        } catch (Exception e) {
            log.error("MQ消息发送失败，orderNo={}, 等待定时补发", order.getOrderNo());
            // 不更新 status，定时任务会扫描 WAIT 记录重新发送
        }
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
