package com.hmdp.internal.read;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.entity.SeckillVoucher;
import com.hmdp.entity.Shop;
import com.hmdp.entity.UserPreference;
import com.hmdp.entity.Voucher;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.dto.ListResult;
import com.hmdp.internal.dto.ProfileResponse;
import com.hmdp.internal.dto.ShopDetail;
import com.hmdp.internal.dto.ShopSummary;
import com.hmdp.internal.dto.VoucherSummary;
import com.hmdp.mapper.UserPreferenceMapper;
import com.hmdp.seckill.SeckillRequestStatus;
import com.hmdp.seckill.SeckillResultService;
import com.hmdp.seckill.SeckillResultVO;
import com.hmdp.service.ISeckillVoucherService;
import com.hmdp.service.IShopService;
import com.hmdp.service.IVoucherService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * M7-01 / M7-07：覆盖 InternalAgentReadService 全部分支并验证秒杀券批量加载消除 N+1。
 */
@ExtendWith(MockitoExtension.class)
class InternalAgentReadServiceBatchTest {

    @Mock
    private IShopService shopService;
    @Mock
    private IVoucherService voucherService;
    @Mock
    private ISeckillVoucherService seckillVoucherService;
    @Mock
    private SeckillResultService seckillResultService;
    @Mock
    private UserPreferenceMapper userPreferenceMapper;

    private InternalAgentReadService service;

    @BeforeEach
    void setUp() {
        service = new InternalAgentReadService();
        ReflectionTestUtils.setField(service, "shopService", shopService);
        ReflectionTestUtils.setField(service, "voucherService", voucherService);
        ReflectionTestUtils.setField(service, "seckillVoucherService", seckillVoucherService);
        ReflectionTestUtils.setField(service, "seckillResultService", seckillResultService);
        ReflectionTestUtils.setField(service, "userPreferenceMapper", userPreferenceMapper);
    }

    @Test
    void loadVouchersUsesSingleBatchQueryEliminatingNPlusOne() {
        Shop shop = new Shop();
        shop.setId(1L);
        shop.setName("蜀香园");
        shop.setAvgPrice(88L);
        shop.setScore(48);
        when(shopService.queryById(1L)).thenReturn(Result.ok(shop));

        Voucher v1 = new Voucher();
        v1.setId(10L);
        v1.setShopId(1L);
        v1.setTitle("秒杀券A");
        v1.setType(1);
        Voucher v2 = new Voucher();
        v2.setId(11L);
        v2.setShopId(1L);
        v2.setTitle("秒杀券B");
        v2.setType(1);
        Voucher v3 = new Voucher();
        v3.setId(12L);
        v3.setShopId(1L);
        v3.setTitle("普通券");
        v3.setType(0);
        when(voucherService.queryVoucherOfShop(1L)).thenReturn(Result.ok(Arrays.asList(v1, v2, v3)));

        SeckillVoucher sv1 = new SeckillVoucher();
        sv1.setVoucherId(10L);
        sv1.setStock(50);
        SeckillVoucher sv2 = new SeckillVoucher();
        sv2.setVoucherId(11L);
        sv2.setStock(20);
        when(seckillVoucherService.listByIds(anyCollection())).thenReturn(Arrays.asList(sv1, sv2));

        ShopDetail detail = service.shopDetail(1L);
        assertEquals("蜀香园", detail.getName());
        assertEquals(3, detail.getVouchers().size());
        assertEquals(50, detail.getVouchers().get(0).getStock());
        assertEquals(20, detail.getVouchers().get(1).getStock());
        // 关键断言：2 张秒杀券只触发 1 次批量 listByIds，不再 N 次 getById
        verify(seckillVoucherService, times(1)).listByIds(anyCollection());
        verify(seckillVoucherService, never()).getById(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void searchShopsNearbyAndSqlFallbackAndValidationBranches() {
        Shop s1 = new Shop();
        s1.setId(1L);
        s1.setName("蜀香园火锅");
        s1.setAvgPrice(88L);
        Shop s2 = new Shop();
        s2.setId(2L);
        s2.setName("高价日料");
        s2.setAvgPrice(300L);
        when(shopService.queryNearby(1, 120.1, 30.2, 1)).thenReturn(Result.ok(Arrays.asList(s1, s2)));

        ListResult<ShopSummary> nearby = service.searchShops("火锅", 1L, 120.1, 30.2, 100L, "score", 1);
        assertEquals(1, nearby.getTotal());
        assertEquals("蜀香园火锅", nearby.getItems().get(0).getName());

        Page<Shop> page = new Page<>(1, 5);
        page.setRecords(Collections.singletonList(s1));
        when(shopService.count(any(Wrapper.class))).thenReturn(1);
        when(shopService.page(any(Page.class), any(Wrapper.class))).thenReturn(page);

        ListResult<ShopSummary> sqlRes = service.searchShops("火锅", 1L, null, null, 100L, "price", 1);
        assertEquals(1, sqlRes.getTotal());

        assertThrows(InternalApiException.class, () -> service.shopDetail(0L));
        when(shopService.queryById(999L)).thenReturn(Result.fail("not found"));
        assertThrows(InternalApiException.class, () -> service.shopDetail(999L));

        assertThrows(InternalApiException.class, () -> service.listVouchers(null, null, 5));
        assertThrows(InternalApiException.class, () -> service.orderResult(" ", 1L));

        SeckillResultVO vo = SeckillResultVO.of("r-1", SeckillRequestStatus.CREATED, 100L, null);
        when(seckillResultService.query("r-1", 1L)).thenReturn(vo);
        assertEquals("CREATED", service.orderResult("r-1", 1L).getStatus());

        UserPreference p = new UserPreference();
        p.setTag("火锅");
        p.setWeight(BigDecimal.valueOf(0.85));
        p.setUpdatedAt(LocalDateTime.now());
        when(userPreferenceMapper.findTop(1L, 8)).thenReturn(Collections.singletonList(p));
        ProfileResponse profile = service.profile(1L, 8);
        assertEquals(1, profile.getTags().size());
    }
}
