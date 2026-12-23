package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.entity.VoucherOrder;
import com.hmdp.seckill.SeckillSubmitResult;

/**
 * 秒杀接单服务。
 * 注意：返回 202 只代表“已受理/排队”，不代表订单已落库。
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

    SeckillSubmitResult seckillVoucher(Long voucherId, String ip);

    /**
     * 显式传入 userId 的重载：内部工具 API 从委托令牌取 sub，
     * 不依赖 UserHolder ThreadLocal，也不接受请求参数里的 userId。
     */
    SeckillSubmitResult seckillVoucher(Long voucherId, String ip, Long userId);
}
