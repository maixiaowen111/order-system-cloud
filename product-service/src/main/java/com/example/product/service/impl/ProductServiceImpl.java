package com.example.product.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.common.exception.BusinessException;
import com.example.product.dto.ProductDTO;
import com.example.product.entity.Product;
import com.example.product.mapper.ProductMapper;
import com.example.product.service.ProductService;
import com.example.product.vo.ProductVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProductServiceImpl implements ProductService {

    private final ProductMapper productMapper;
    private final RedisTemplate<String, Object> redisTemplate;

    private static final String CACHE_PREFIX = "product:detail:";
    private static final int CACHE_TTL = 30;

    @Override
    public Page<ProductVO> page(Integer pageNum, Integer pageSize, String category) {
        LambdaQueryWrapper<Product> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Product::getStatus, 1).eq(Product::getDeleted, 0);
        if (StringUtils.hasText(category)) {
            wrapper.eq(Product::getCategory, category);
        }
        wrapper.orderByDesc(Product::getCreateTime);
        Page<Product> page = new Page<>(pageNum, pageSize);
        Page<Product> result = productMapper.selectPage(page, wrapper);
        List<ProductVO> vos = result.getRecords().stream().map(this::toVO).collect(Collectors.toList());
        Page<ProductVO> voPage = new Page<>(pageNum, pageSize, result.getTotal());
        voPage.setRecords(vos);
        return voPage;
    }

    @Override
    public Page<ProductVO> adminPage(Integer pageNum, Integer pageSize) {
        LambdaQueryWrapper<Product> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(Product::getDeleted, 0).orderByDesc(Product::getCreateTime);
        Page<Product> page = new Page<>(pageNum, pageSize);
        Page<Product> result = productMapper.selectPage(page, wrapper);
        List<ProductVO> vos = result.getRecords().stream().map(this::toVO).collect(Collectors.toList());
        Page<ProductVO> voPage = new Page<>(pageNum, pageSize, result.getTotal());
        voPage.setRecords(vos);
        return voPage;
    }

    @Override
    public ProductVO detail(Long id) {
        String key = CACHE_PREFIX + id;
        Object cached = redisTemplate.opsForValue().get(key);
        if (cached != null) {
            if ("NULL".equals(cached)) throw new BusinessException(404, "商品不存在");
            return (ProductVO) cached;
        }
        Product product = getById(id);
        if (product == null || product.getDeleted() == 1) {
            redisTemplate.opsForValue().set(key, "NULL", 1, TimeUnit.MINUTES);
            throw new BusinessException(404, "商品不存在");
        }
        ProductVO vo = toVO(product);
        int ttl = CACHE_TTL + new Random().nextInt(10);
        redisTemplate.opsForValue().set(key, vo, ttl, TimeUnit.MINUTES);
        return vo;
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductVO create(ProductDTO dto) {
        validateProductDTO(dto);
        Product product = new Product();
        product.setName(dto.getName());
        product.setDescription(dto.getDescription());
        product.setPrice(dto.getPrice());
        product.setStock(dto.getStock());
        product.setCategory(dto.getCategory());
        product.setStatus(1);
        productMapper.insert(product);
        redisTemplate.delete(CACHE_PREFIX + product.getId());
        return toVO(product);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public ProductVO update(Long id, ProductDTO dto) {
        validateProductDTO(dto);
        Product product = getById(id);
        product.setName(dto.getName());
        product.setDescription(dto.getDescription());
        product.setPrice(dto.getPrice());
        product.setStock(dto.getStock());
        product.setCategory(dto.getCategory());
        productMapper.updateById(product);
        redisTemplate.delete(CACHE_PREFIX + id);
        return toVO(product);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateStatus(Long id, Integer status) {
        validateStatus(status);
        Product product = getById(id);
        product.setStatus(status);
        productMapper.updateById(product);
        redisTemplate.delete(CACHE_PREFIX + id);
    }

    // ============ 参数校验（Service 层兜底，不能只依赖 Controller 的 Bean Validation） ============

    /** 商品新增/修改共用的参数规则：价格必须 > 0，库存必须 >= 0。写库前拦死，非法绝不落库。 */
    private void validateProductDTO(ProductDTO dto) {
        if (dto.getPrice() == null) {
            throw new BusinessException(400, "商品价格不能为空");
        }
        if (dto.getPrice().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "商品价格必须大于 0");
        }
        if (dto.getStock() == null) {
            throw new BusinessException(400, "库存数量不能为空");
        }
        if (dto.getStock() < 0) {
            throw new BusinessException(400, "库存不能为负数");
        }
    }

    /** 商品状态只允许 0（下架）/ 1（上架），其他值一律 400，不落库。 */
    private void validateStatus(Integer status) {
        if (status == null || (status != 0 && status != 1)) {
            throw new BusinessException(400, "商品状态只能为 0 或 1");
        }
    }

    private Product getById(Long id) {
        Product product = productMapper.selectById(id);
        if (product == null || product.getDeleted() == 1) {
            throw new BusinessException(404, "商品不存在");
        }
        return product;
    }

    private ProductVO toVO(Product p) {
        ProductVO vo = new ProductVO();
        vo.setId(p.getId());
        vo.setName(p.getName());
        vo.setDescription(p.getDescription());
        vo.setPrice(p.getPrice());
        vo.setStock(p.getStock());
        vo.setCategory(p.getCategory());
        vo.setStatus(p.getStatus());
        vo.setCreateTime(p.getCreateTime());
        return vo;
    }
}
