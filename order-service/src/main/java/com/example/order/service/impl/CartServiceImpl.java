package com.example.order.service.impl;

import com.baomidou.dynamic.datasource.annotation.DS;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.order.dto.AddCartDTO;
import com.example.order.entity.Cart;
import com.example.order.feign.ProductFeignClient;
import com.example.order.mapper.CartMapper;
import com.example.order.service.CartService;
import com.example.order.vo.CartVO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class CartServiceImpl implements CartService {

    private final CartMapper cartMapper;
    private final ProductFeignClient productFeignClient;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void add(AddCartDTO dto) {
        // 0. 参数校验：productId 非空正数 + quantity 在 [1,999]。
        //    数量不拦的话，负数会一路进库存公式 stock - quantity——quantity=-5 让库存反向 +5。
        if (dto.getProductId() == null || dto.getProductId() < 1) {
            throw new BusinessException(400, "商品不能为空");
        }
        validateQuantity(dto.getQuantity());

        // 通过 Feign 校验商品
        Map<String, Object> result = productFeignClient.detail(dto.getProductId());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        if (data == null) throw new BusinessException(400, "商品不存在");

        // 已有则合并
        LambdaQueryWrapper<Cart> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Cart::getUserId, UserContext.getUserId())
               .eq(Cart::getProductId, dto.getProductId());
        Cart exist = cartMapper.selectOne(wrapper);
        if (exist != null) {
            // 已有，累加数量——但合并后的总数量也要 ≤999，超了直接 400，绝不写库
            int merged = exist.getQuantity() + dto.getQuantity();
            if (merged > 999) {
                throw new BusinessException(400, "购物车商品总数量不能超过 999");
            }
            exist.setQuantity(merged);
            cartMapper.updateById(exist);
        } else {
            Cart cart = new Cart();
            cart.setUserId(UserContext.getUserId());
            cart.setProductId(dto.getProductId());
            cart.setQuantity(dto.getQuantity());
            cartMapper.insert(cart);
        }
    }

    @Override
    @DS("slave")
    public List<CartVO> myCart() {
        LambdaQueryWrapper<Cart> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Cart::getUserId, UserContext.getUserId())
               .orderByDesc(Cart::getCreateTime);
        List<Cart> list = cartMapper.selectList(wrapper);
        if (list.isEmpty()) return new ArrayList<>();

        return list.stream().map(cart -> {
            CartVO vo = new CartVO();
            vo.setId(cart.getId());
            vo.setProductId(cart.getProductId());
            vo.setQuantity(cart.getQuantity());

            // 通过 Feign 获取商品信息
            Map<String, Object> result = productFeignClient.detail(cart.getProductId());
            Map<String, Object> data = (Map<String, Object>) result.get("data");
            if (data != null) {
                vo.setProductName((String) data.get("name"));
                vo.setProductPrice(new BigDecimal(data.get("price").toString()));
                vo.setTotalPrice(vo.getProductPrice().multiply(BigDecimal.valueOf(cart.getQuantity())));
            }
            vo.setCreateTime(cart.getCreateTime());
            return vo;
        }).toList();
    }

    @Override
    public void updateQuantity(Long cartId, Integer quantity) {
        // 先拦非法数量：0/负数/超上限都别进库里（负数同理会反向加库存）
        validateQuantity(quantity);
        Cart cart = requireOwnedCart(cartId);
        cart.setQuantity(quantity);
        cartMapper.updateById(cart);
    }

    /** 数量合法性：>0 且 ≤999。0 和负数会让库存公式 stock - quantity 反向加库存，必须拦死 */
    private void validateQuantity(Integer quantity) {
        if (quantity == null) {
            throw new BusinessException(400, "数量不能为空");
        }
        if (quantity < 1) {
            throw new BusinessException(400, "数量必须大于 0");
        }
        if (quantity > 999) {
            throw new BusinessException(400, "数量不能超过 999");
        }
    }

    @Override
    public void remove(Long cartId) {
        Cart cart = requireOwnedCart(cartId);
        cartMapper.deleteById(cartId);
    }

    /**
     * 购物车归属校验：改/删只能动自己的记录（add/myCart 都按 UserContext 隔离，
     * 唯独改/删之前直接按 cartId 操作，任何人拿到 id 就能改别人的购物车 → 越权）。
     */
    private Cart requireOwnedCart(Long cartId) {
        Cart cart = cartMapper.selectById(cartId);
        if (cart == null) throw new BusinessException(404, "购物车记录不存在");
        Long current = UserContext.getUserId();
        if (current == null) throw new BusinessException(401, "缺少用户身份");
        if (!current.equals(cart.getUserId())) {
            throw new BusinessException(403, "无权访问该购物车记录");
        }
        return cart;
    }
}
