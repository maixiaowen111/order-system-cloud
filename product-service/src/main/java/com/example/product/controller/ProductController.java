package com.example.product.controller;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.common.Result;
import com.example.common.context.UserContext;
import com.example.common.exception.BusinessException;
import com.example.product.dto.ProductDTO;
import com.example.product.service.ProductService;
import com.example.product.vo.ProductVO;
import lombok.RequiredArgsConstructor;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/product")
@RequiredArgsConstructor
public class ProductController {

    private final ProductService productService;

    @GetMapping("/page")
    public Result<Page<ProductVO>> page(@RequestParam(defaultValue = "1") Integer pageNum,
                                        @RequestParam(defaultValue = "10") Integer pageSize,
                                        @RequestParam(required = false) String category) {
        return Result.success(productService.page(pageNum, pageSize, category));
    }

    @GetMapping("/admin/page")
    public Result<Page<ProductVO>> adminPage(@RequestParam(defaultValue = "1") Integer pageNum,
                                             @RequestParam(defaultValue = "20") Integer pageSize) {
        if (!UserContext.isAdmin()) throw new BusinessException(403, "无权限");
        return Result.success(productService.adminPage(pageNum, pageSize));
    }

    @GetMapping("/{id}")
    public Result<ProductVO> detail(@PathVariable Long id) {
        return Result.success(productService.detail(id));
    }

    @PostMapping
    public Result<ProductVO> create(@Validated @RequestBody ProductDTO dto) {
        if (!UserContext.isAdmin()) throw new BusinessException(403, "无权限");
        return Result.success(productService.create(dto));
    }

    @PutMapping("/{id}")
    public Result<ProductVO> update(@PathVariable Long id, @Validated @RequestBody ProductDTO dto) {
        if (!UserContext.isAdmin()) throw new BusinessException(403, "无权限");
        return Result.success(productService.update(id, dto));
    }

    @PutMapping("/{id}/status")
    public Result<Void> updateStatus(@PathVariable Long id, @RequestParam Integer status) {
        if (!UserContext.isAdmin()) throw new BusinessException(403, "无权限");
        if (status == null || (status != 0 && status != 1)) {
            throw new BusinessException(400, "商品状态只能为 0 或 1");
        }
        productService.updateStatus(id, status);
        return Result.success();
    }
}
