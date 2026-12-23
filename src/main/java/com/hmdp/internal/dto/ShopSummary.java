package com.hmdp.internal.dto;

import com.hmdp.entity.Shop;
import lombok.Data;

/**
 * 店铺摘要（M3-04）。只保留 Agent 推荐需要的字段，避免把实体整包透出。
 * score 由库里的 48 转成 4.8，与前端/用户语言一致。
 */
@Data
public class ShopSummary {

    private Long shopId;
    private String name;
    private Long typeId;
    private Double score;
    private Long avgPrice;
    private Double distanceKm;
    private String area;
    private String address;
    private Integer sold;
    private Integer comments;
    private String image;

    public static ShopSummary from(Shop shop) {
        if (shop == null) {
            return null;
        }
        ShopSummary summary = new ShopSummary();
        summary.setShopId(shop.getId());
        summary.setName(shop.getName());
        summary.setTypeId(shop.getTypeId());
        summary.setScore(shop.getScore() == null ? null : shop.getScore() / 10.0);
        summary.setAvgPrice(shop.getAvgPrice());
        summary.setDistanceKm(shop.getDistance() == null ? null
                : Math.round(shop.getDistance() * 10.0) / 10.0);
        summary.setArea(shop.getArea());
        summary.setAddress(shop.getAddress());
        summary.setSold(shop.getSold());
        summary.setComments(shop.getComments());
        if (shop.getImages() != null && !shop.getImages().isEmpty()) {
            summary.setImage(shop.getImages().split(",")[0]);
        }
        return summary;
    }
}
