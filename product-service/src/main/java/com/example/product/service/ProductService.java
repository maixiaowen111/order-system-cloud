package com.example.product.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.product.dto.ProductDTO;
import com.example.product.vo.ProductVO;

public interface ProductService {
    Page<ProductVO> page(Integer pageNum, Integer pageSize, String category);
    Page<ProductVO> adminPage(Integer pageNum, Integer pageSize);
    ProductVO detail(Long id);
    ProductVO create(ProductDTO dto);
    ProductVO update(Long id, ProductDTO dto);
    void updateStatus(Long id, Integer status);
}
