package com.example.order.validate;

/**
 * 订单校验责任链 — 抽象处理器
 *
 * 每个 Handler 做一件事：校验通过 → 交给下一个；校验失败 → 记录错误
 *
 * 扩展方式：新增校验规则 = 新增一个子类，加到链里，不改任何已有代码（开闭原则）
 */
public abstract class OrderValidateHandler {

    /** 下一个处理器 */
    private OrderValidateHandler next;

    public OrderValidateHandler setNext(OrderValidateHandler next) {
        this.next = next;
        return next;  // 返回 next 支持链式调用：handler1.setNext(h2).setNext(h3)
    }

    /**
     * 执行校验
     * 模板方法：先调自己的 doValidate，再调下一个
     */
    public void validate(OrderValidateContext ctx) {
        doValidate(ctx);
        if (next != null) {
            next.validate(ctx);
        }
    }

    /** 子类实现具体校验逻辑 */
    protected abstract void doValidate(OrderValidateContext ctx);
}
