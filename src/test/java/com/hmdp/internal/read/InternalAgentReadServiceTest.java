package com.hmdp.internal.read;

import com.hmdp.entity.Shop;
import com.hmdp.entity.UserPreference;
import com.hmdp.internal.dto.ListResult;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.mapper.UserPreferenceMapper;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IShopService;
import com.hmdp.service.IVoucherService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InternalAgentReadServiceTest {

    @Mock
    private IShopService shopService;
    @Mock
    private IVoucherService voucherService;
    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private com.hmdp.seckill.SeckillResultService seckillResultService;
    @Mock
    private UserPreferenceMapper userPreferenceMapper;

    @InjectMocks
    private InternalAgentReadService service;

    @Test
    void searchCapsItemsAtFiveButReportsTotal() {
        when(shopService.count(any())).thenReturn(12);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Shop> page =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(1, 5);
        page.setRecords(Arrays.asList(shop(1L), shop(2L), shop(3L), shop(4L), shop(5L)));
        page.setTotal(12);
        when(shopService.page(any(), any())).thenReturn(page);

        ListResult<ShopSummary> result = service.searchShops(null, null, null, null, null, "score", 1);

        assertEquals(5, result.getItems().size());
        assertEquals(12, result.getTotal());
        assertTrue(result.isTruncated());
        assertEquals(4.8, result.getItems().get(0).getScore());
    }

    @Test
    void profileReturnsOnlyTopTagsWithRoundedWeights() {
        UserPreference first = new UserPreference()
                .setUserId(1L).setTag("火锅").setWeight(new BigDecimal("3.14159"))
                .setUpdatedAt(LocalDateTime.of(2026, 11, 20, 10, 0));
        UserPreference second = new UserPreference()
                .setUserId(1L).setTag("川菜").setWeight(new BigDecimal("2"))
                .setUpdatedAt(LocalDateTime.of(2026, 11, 21, 10, 0));
        when(userPreferenceMapper.findTop(1L, 8)).thenReturn(Arrays.asList(first, second));

        ProfileResponse profile = service.profile(1L, 8);

        assertEquals(1L, profile.getUserId());
        assertEquals(2, profile.getTags().size());
        assertEquals("火锅", profile.getTags().get(0).getTag());
        assertEquals(3.142, profile.getTags().get(0).getWeight());
        assertEquals(LocalDateTime.of(2026, 11, 21, 10, 0), profile.getUpdatedAt());
        assertFalse(profile.getTags().isEmpty());
    }

    @Test
    void profileClampsLimit() {
        when(userPreferenceMapper.findTop(1L, 20)).thenReturn(java.util.Collections.emptyList());
        ProfileResponse profile = service.profile(1L, 999);
        assertTrue(profile.getTags().isEmpty());
    }

    private Shop shop(Long id) {
        Shop shop = new Shop();
        shop.setId(id);
        shop.setName("店" + id);
        shop.setScore(48);
        shop.setAvgPrice(88L);
        return shop;
    }
}
