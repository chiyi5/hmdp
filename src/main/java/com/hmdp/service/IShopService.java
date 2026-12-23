package com.hmdp.service;

import com.hmdp.dto.Result;
import com.hmdp.entity.Shop;
import com.baomidou.mybatisplus.extension.service.IService;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IShopService extends IService<Shop> {
    Result queryById(long id);

    Result update(Shop shop);

    /** 附近商铺查询（Geo + 热度加权）。 */
    Result queryNearby(Integer typeId, Double x, Double y, Integer current);
}
