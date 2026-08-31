package com.example.order.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.common.util.SnowflakeIdGenerator;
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
import java.util.*;
import java.util.stream.Collectors;

/**
 * 订单服务实现（微服务版）
 *
 * 和单体版的关键区别：
 *   ① 扣库存 → 调用 stock-service（OpenFeign），不再直接操作 t_product
 *   ② 查商品信息 → 调用 product-service（OpenFeign）
 *   ③ 远程库存操作不靠本地事务保证——见 create 的补偿、cancel 的 Outbox
 *
 * 分布式一致性（本次加的核心）：
 *   · create：扣库存是远程调用，不在本地事务里。先把订单号生成出来当幂等键，
 *     逐个商品远程扣减；本地落库失败时，把"已成功扣减的项"按幂等键补偿还回去。
 *     补偿同步失败不放弃：进持久化补偿任务（STOCK_COMPENSATE 事件）由调度器自动重试。
 *   · Outbox 事件序列化失败一律抛异常回滚——订单/取消与事件必须同事务共存亡，
 *     绝不允许"业务提交了、事件没有"的中间态。
 *   · cancel：抢到取消权后不在这里同步远程还库存（远程调用超时会卡住本地事务、
 *     回滚还会把"已取消"状态撤掉），而是写一条 STOCK_RESTORE 的 Outbox 事件，
 *     和取消同事务落库，交给 EventRetryScheduler 独立补发，带幂等键防重复还。
 *   · stock-service 端：原子 UPDATE + (orderNo, productId, operation) 幂等键，
 *     保证 Feign 重试/调度器补发绝不双扣/双还。
 *   · create 支持可选 clientRequestId（客户端幂等键）：同一键只落一个订单，
 *     网络重试/重复提交直接回放已有订单，防重复下单（唯一索引 + 预检查回放双保险）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderServiceImpl implements OrderService {

    /** Outbox 事件类型：订单创建（发 MQ） */
    private static final String EVENT_ORDER_CREATED = "ORDER_CREATED";
    /** Outbox 事件类型：取消订单恢复库存（调度器 Feign 补发） */
    private static final String EVENT_STOCK_RESTORE = "STOCK_RESTORE";

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final CartMapper cartMapper;
    private final StockFeignClient stockFeignClient;
    private final ProductFeignClient productFeignClient;
    private final EventRecordMapper eventRecordMapper;
    private final ObjectMapper objectMapper;
    private final OrderValidateHandler orderValidateChain;
    private final CompensationService compensationService;
    private final SnowflakeIdGenerator snowflakeIdGenerator;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderVO create(CreateOrderDTO dto) {
        Long userId = UserContext.getUserId();

        // 0. 幂等键（可选）：同一 clientRequestId 只允许一个订单。
        //    客户端网络重试/重复提交时，先校验请求内容与已有订单一致再回放——同键不同内容直接报参数冲突。
        //    并发竞态：两个同键请求同时越过预检查 → 各自远程扣库存 → 一个 insert 命中唯一键
        //    uk_client_request_id，另一个撞键抛 DuplicateKeyException → 走下方 catch 补偿回库存，
        //    客户端重试时预检查命中回放。唯一键是最终闸门，预检查只是挡掉常见重复。
        String clientRequestId = dto.getClientRequestId();
        if (clientRequestId != null && !clientRequestId.isBlank()) {
            Order existing = orderMapper.selectOne(new LambdaQueryWrapper<Order>()
                    .eq(Order::getClientRequestId, clientRequestId));
            if (existing != null) {
                checkOwner(existing);   // 幂等键也是资源：不能拿别人的键回放别人的订单
                assertSameRequestContent(dto, existing);   // 同键不同内容 → 400 参数冲突
                log.info("幂等命中（下单）：clientRequestId={} 已下单，回放订单 orderNo={}",
                        clientRequestId, existing.getOrderNo());
                return buildVO(existing, loadItems(existing.getId()));
            }
        }

        // 1. 查出购物车——必须全部属于当前用户。
        //    cartId 是客户端传入的，不能只 selectBatchIds 查出来就用：那会拿到别人的购物车
        //    记录来下单、并删掉对方的购物车（越权）。按 userId 过滤后数量对不上
        //    （有 cartId 不存在或不属于自己）→ 直接 403，绝不拿部分记录继续下单。
        List<Long> requestedCartIds = dto.getCartIds();
        long distinctCartCount = requestedCartIds.stream().distinct().count();
        List<Cart> cartList = cartMapper.selectList(new LambdaQueryWrapper<Cart>()
                .eq(Cart::getUserId, userId)
                .in(Cart::getId, requestedCartIds));
        if (cartList.size() != distinctCartCount) {
            throw new BusinessException(403, "部分购物车记录不存在或不属于当前用户");
        }

        // 2. 责任链校验：cartNotEmpty → cartQuantity（1~999，防负数反向加库存）→ productStatus
        OrderValidateContext ctx = new OrderValidateContext();
        ctx.setCartList(cartList);
        orderValidateChain.validate(ctx);
        if (ctx.hasError()) {
            throw new BusinessException(400, String.join("; ", ctx.getErrors()));
        }

        // 订单号提前生成：它是扣库存幂等键的一部分（orderNo+productId+operation）
        String orderNo = generateOrderNo(userId);

        BigDecimal totalAmount = BigDecimal.ZERO;
        List<OrderItem> orderItems = new ArrayList<>();
        // 本次已成功扣减的项：本地落库失败时按它补偿还库存
        List<Map<String, Object>> deductedItems = new ArrayList<>();
        Order order = null;

        try {
            // 3. 逐条处理：查商品 + 远程扣库存（带幂等键 orderNo）
            for (Cart cart : cartList) {
                Map<String, Object> productMap = productFeignClient.detail(cart.getProductId());
                Map<String, Object> productData = (Map<String, Object>) productMap.get("data");
                if (productData == null) {
                    throw new BusinessException(400, "商品不存在");
                }
                String productName = (String) productData.get("name");
                BigDecimal productPrice = new BigDecimal(productData.get("price").toString());

                Map<String, Object> deductBody = new HashMap<>();
                deductBody.put("orderNo", orderNo);
                deductBody.put("productId", cart.getProductId());
                deductBody.put("quantity", cart.getQuantity());
                Map<String, Object> deductResult = stockFeignClient.deduct(deductBody);
                // stock-service 返回 {"code":200, "data":{"price":8999.00}}，只有扣成功才返回
                deductedItems.add(Map.of("productId", cart.getProductId(), "quantity", cart.getQuantity()));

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

            // 4. 本地落库：订单 + 明细 + 事件 + 删购物车（同一事务）
            order = new Order();
            order.setOrderNo(orderNo);
            order.setUserId(userId);
            order.setTotalAmount(totalAmount);
            order.setStatus("WAIT_PAY");
            order.setReceiverName(dto.getReceiverName());
            order.setReceiverPhone(dto.getReceiverPhone());
            order.setReceiverAddress(dto.getReceiverAddress());
            order.setClientRequestId(clientRequestId);   // 可为 null（不带幂等键的旧客户端）
            // 请求指纹：收货信息 + 商品明细落成不可变快照，幂等回放直接比它（不依赖购物车是否还在）
            order.setRequestFingerprint(buildRequestFingerprint(dto, cartList));
            orderMapper.insert(order);

            for (OrderItem item : orderItems) {
                item.setOrderId(order.getId());
                item.setOrderNo(orderNo);
                orderItemMapper.insert(item);
            }

            cartMapper.deleteBatchIds(dto.getCartIds());
            recordOrderEvent(order);   // Outbox：ORDER_CREATED 事件与订单同事务落库
        } catch (RuntimeException e) {
            // 本地事务回滚挡不住"远程已经扣掉的库存"——补偿还回去。
            // 补偿带幂等键（orderNo+productId+RESTORE），stock-service 端绝不让它重复加。
            compensateDeducts(orderNo, deductedItems);
            throw e;
        }

        log.info("订单创建成功，orderNo={}, totalAmount={}", orderNo, totalAmount);
        return buildVO(order, orderItems);
    }

    @Override
    @DS("slave")
    public OrderVO detail(Long id) {
        Order order = orderMapper.selectById(id);
        if (order == null) throw new BusinessException(404, "订单不存在");
        checkOwner(order);   // 订单含收件人姓名/电话/地址，绝不能给非本人看
        return buildVO(order, loadItems(id));
    }

    /** 查订单明细（幂等回放和 detail 共用） */
    private List<OrderItem> loadItems(Long orderId) {
        LambdaQueryWrapper<OrderItem> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OrderItem::getOrderId, orderId);
        return orderItemMapper.selectList(wrapper);
    }

    /**
     * 幂等回放前的参数冲突校验：同 clientRequestId 的下单请求内容必须与已有订单一致，否则 400——
     * 客户端不能拿同一个幂等键去下内容不同的单，否则回放会返回一份"和这次请求对不上"的订单。
     * 收货信息逐字段比对（有一方没填就跳过，无法判断就不拦）；商品明细比对新请求购物车
     * （合法重试的购物车已删、查不到 → 跳过，收货信息对得上就放行；换了商品 → 指纹不一致 → 报冲突）。
     */
    private void assertSameRequestContent(CreateOrderDTO dto, Order existing) {
        compareReceiverField("收货人", dto.getReceiverName(), existing.getReceiverName());
        compareReceiverField("收货电话", dto.getReceiverPhone(), existing.getReceiverPhone());
        compareReceiverField("收货地址", dto.getReceiverAddress(), existing.getReceiverAddress());

        // 商品内容比对：优先比"创建时保存的请求指纹"——它是不可变快照，不依赖购物车是否还在。
        List<Cart> cartList = cartMapper.selectBatchIds(dto.getCartIds());
        if (CollectionUtils.isEmpty(cartList)) {
            return;   // 合法重试：购物车已删，无法比对商品，收货信息对得上就放行
        }
        String storedFingerprint = existing.getRequestFingerprint();
        if (storedFingerprint != null) {
            // 有指纹：直接比对新请求算出的指纹。同 key 不同商品/数量/收货信息 → 400 参数冲突。
            if (!buildRequestFingerprint(dto, cartList).equals(storedFingerprint)) {
                throw new BusinessException(400,
                        "clientRequestId 已用于不同的下单内容，请更换幂等键或核对参数");
            }
            return;
        }
        // 老订单（升级前创建）没有指纹：退回按订单明细比对，兼容历史数据。
        List<OrderItem> existingItems = loadItems(existing.getId());
        if (CollectionUtils.isEmpty(existingItems)) {
            return;   // 老订单无明细，无从比对
        }
        if (!itemFingerprint(cartList).equals(orderItemsFingerprint(existingItems))) {
            throw new BusinessException(400,
                    "clientRequestId 已用于不同的下单内容（商品不一致），请更换幂等键或核对参数");
        }
    }

    /**
     * 下单请求指纹：收货信息 + 商品明细（productId:quantity 排序拼接）合并成一份 JSON 快照。
     * 创建订单时落库，幂等回放时直接比对新请求算出的指纹——这份快照在创建时固定，
     * 不依赖购物车是否还在（下单成功后购物车已被删）。
     */
    private String buildRequestFingerprint(CreateOrderDTO dto, List<Cart> cartList) {
        try {
            Map<String, Object> fp = new LinkedHashMap<>();
            fp.put("receiverName", dto.getReceiverName());
            fp.put("receiverPhone", dto.getReceiverPhone());
            fp.put("receiverAddress", dto.getReceiverAddress());
            fp.put("items", itemFingerprint(cartList));
            return objectMapper.writeValueAsString(fp);
        } catch (Exception e) {
            throw new RuntimeException("下单请求指纹序列化失败", e);
        }
    }

    private void compareReceiverField(String label, String dtoValue, String existingValue) {
        if (dtoValue != null && existingValue != null && !dtoValue.equals(existingValue)) {
            throw new BusinessException(400,
                    "clientRequestId 已用于不同的下单内容（" + label + "不一致），请更换幂等键或核对参数");
        }
    }

    /** 商品内容指纹：productId:quantity 排序后拼接，顺序无关地比对"买了什么、各多少" */
    private String itemFingerprint(List<Cart> carts) {
        return carts.stream()
                .sorted(Comparator.comparing(Cart::getProductId))
                .map(c -> c.getProductId() + ":" + c.getQuantity())
                .collect(Collectors.joining(","));
    }

    private String orderItemsFingerprint(List<OrderItem> items) {
        return items.stream()
                .sorted(Comparator.comparing(OrderItem::getProductId))
                .map(i -> i.getProductId() + ":" + i.getQuantity())
                .collect(Collectors.joining(","));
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

        // 抢到取消权才安排恢复库存——但不在本地事务里同步调远程还库存：
        //   · 远程调用超时会把本地事务一起拖垮、回滚撤销"已取消"，得不偿失；
        //   · 改成写一条 STOCK_RESTORE 的 Outbox 事件（与取消同事务落库），
        //     提交后由 EventRetryScheduler 独立补发，带幂等键，超时自动重试。
        LambdaQueryWrapper<OrderItem> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(OrderItem::getOrderId, orderId);
        recordStockRestoreEvent(order.getOrderNo(), orderItemMapper.selectList(wrapper));
        log.info("订单已取消，orderNo={}，库存恢复交给调度器补发", order.getOrderNo());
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
     * 订单号：雪花算法 + 基因法。
     * 之前是「时间戳(14) + UUID 前 6 位」——无序随机，B+Tree 插入频繁页分裂；换成雪花号后
     * 趋势递增、全局唯一、分布式下安全；低 8 位嵌入 userId 推导的分片号（基因法），
     * 将来分库分表后拿到订单号 & 0xFF 即可算出分片，按单号查单直接路由、不广播。
     */
    private String generateOrderNo(Long userId) {
        return Long.toString(snowflakeIdGenerator.nextId(userId));
    }

    /**
     * 下单失败补偿：把本次已成功扣减的库存按幂等键还回去。
     * 补偿在本地事务回滚之后才真正有意义，所以放在 catch 里、异常重抛前执行。
     * stock-service 的 restore 带幂等键，补偿重复调用不会凭空加库存。
     *
     * 补偿本身也可能失败（下游暂时不可用）——不能只打印日志就放弃，否则库存永久少扣：
     * 同步恢复失败的项转入持久化补偿任务（CompensationService，REQUIRES_NEW 独立事务
     * 落 STOCK_COMPENSATE 事件），由 EventRetryScheduler 定时补发、自动重试，
     * 直到成功或超过最大重试进入死信（FAIL）。
     */
    private void compensateDeducts(String orderNo, List<Map<String, Object>> deductedItems) {
        if (deductedItems.isEmpty()) {
            return;
        }
        log.warn("下单失败，补偿恢复已扣库存，orderNo={}, 商品数={}", orderNo, deductedItems.size());
        for (Map<String, Object> item : deductedItems) {
            Map<String, Object> body = new HashMap<>();
            body.put("orderNo", orderNo);
            body.put("productId", item.get("productId"));
            body.put("quantity", item.get("quantity"));
            try {
                stockFeignClient.restore(body);
            } catch (Exception e) {
                log.error("同步补偿恢复库存失败，转入持久化补偿任务，orderNo={}, productId={}",
                        orderNo, item.get("productId"), e);
                compensationService.enqueueRestore(orderNo,
                        ((Number) item.get("productId")).longValue(),
                        ((Number) item.get("quantity")).intValue());
            }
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
        record.setEventType(EVENT_ORDER_CREATED);
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("orderNo", order.getOrderNo());
            data.put("userId", order.getUserId());
            data.put("totalAmount", order.getTotalAmount());
            data.put("receiverPhone", order.getReceiverPhone());
            data.put("receiverName", order.getReceiverName());
            record.setEventData(objectMapper.writeValueAsString(data));
        } catch (Exception e) {
            // 序列化失败必须抛异常回滚整个下单事务：宁可让订单不提交，也绝不能让
            // "订单提交了、事件没有"出现——否则下游（积分/短信）永远收不到创建通知。
            throw new IllegalStateException("订单事件序列化失败，orderNo=" + order.getOrderNo(), e);
        }
        record.setStatus("WAIT");
        record.setRetryCount(0);
        record.setMaxRetry(3);
        record.setNextRetryTime(LocalDateTime.now());
        eventRecordMapper.insert(record);
        log.info("订单事件已落库，orderNo={}，等待独立发布器补发", order.getOrderNo());
    }

    /**
     * 记录取消订单恢复库存的 Outbox 事件（STOCK_RESTORE）。
     * 和"取消"同事务落库，本地提交后由 EventRetryScheduler 调 stock-service 补发，
     * 每项带幂等键，调度器重试/超时都不会重复加库存。
     */
    private void recordStockRestoreEvent(String orderNo, List<OrderItem> items) {
        EventRecord record = new EventRecord();
        record.setOrderNo(orderNo);
        record.setEventType(EVENT_STOCK_RESTORE);
        try {
            List<Map<String, Object>> itemData = items.stream().map(i -> {
                Map<String, Object> m = new HashMap<>();
                m.put("productId", i.getProductId());
                m.put("quantity", i.getQuantity());
                return m;
            }).collect(Collectors.toList());
            Map<String, Object> data = new HashMap<>();
            data.put("orderNo", orderNo);
            data.put("items", itemData);
            record.setEventData(objectMapper.writeValueAsString(data));
        } catch (Exception e) {
            // 序列化失败必须抛异常回滚整个取消事务：宁可取消不生效（订单留在 WAIT_PAY，
            // 用户还能再取消一次），也绝不能让"订单已取消、库存恢复事件没有"出现——
            // 否则库存永久不还，后续也不会有人补发。
            throw new IllegalStateException("库存恢复事件序列化失败，orderNo=" + orderNo, e);
        }
        record.setStatus("WAIT");
        record.setRetryCount(0);
        record.setMaxRetry(3);
        record.setNextRetryTime(LocalDateTime.now());
        eventRecordMapper.insert(record);
        log.info("库存恢复事件已落库，orderNo={}，等待调度器补发", orderNo);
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
