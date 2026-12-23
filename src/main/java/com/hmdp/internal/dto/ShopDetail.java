package com.hmdp.internal.dto;

import com.hmdp.entity.Shop;
import com.hmdp.entity.Voucher;
import lombok.Data;

import java.util.List;

/** 店铺详情：基础字段 + 最多 5 张券。 */
@Data
public class ShopDetail {

    private Long shopId;
    private String name;
    private Long typeId;
    private String area;
    private String address;
    private Double x;
    private Double y;
    private Double score;
    private Long avgPrice;
    private Integer sold;
    private Integer comments;
    private String openHours;
    private List<String> images;
    private List<VoucherSummary> vouchers;

    public static ShopDetail from(Shop shop, List<Voucher> vouchers) {
        if (shop == null) {
            return null;
        }
        ShopDetail detail = new ShopDetail();
        detail.setShopId(shop.getId());
        detail.setName(shop.getName());
        detail.setTypeId(shop.getTypeId());
        detail.setArea(shop.getArea());
        detail.setAddress(shop.getAddress());
        detail.setX(shop.getX());
        detail.setY(shop.getY());
        detail.setScore(shop.getScore() == null ? null : shop.getScore() / 10.0);
        detail.setAvgPrice(shop.getAvgPrice());
        detail.setSold(shop.getSold());
        detail.setComments(shop.getComments());
        detail.setOpenHours(shop.getOpenHours());
        if (shop.getImages() != null && !shop.getImages().isEmpty()) {
            detail.setImages(java.util.Arrays.asList(shop.getImages().split(",")));
        }
        detail.setVouchers(vouchers == null ? java.util.Collections.emptyList()
                : vouchers.stream().map(VoucherSummary::from).collect(java.util.stream.Collectors.toList()));
        return detail;
    }
}
