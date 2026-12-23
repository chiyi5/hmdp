package com.hmdp.internal.write;

import com.hmdp.entity.UserVoucher;
import com.hmdp.entity.Voucher;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.internal.dto.WriteResult;
import com.hmdp.mapper.UserVoucherMapper;
import com.hmdp.service.IVoucherService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class VoucherClaimServiceTest {

    @Mock
    private IVoucherService voucherService;

    @Mock
    private UserVoucherMapper userVoucherMapper;

    @InjectMocks
    private VoucherClaimService service;

    @Test
    void claimsOrdinaryVoucherOnce() {
        when(voucherService.getById(10L)).thenReturn(voucher(10L, 0, 1));
        when(userVoucherMapper.insert(any(UserVoucher.class))).thenReturn(1);

        WriteResult result = service.claim(1L, 10L);

        assertEquals("CLAIMED", result.getStatus());
        assertEquals(10L, result.getVoucherId());
    }

    @Test
    void duplicateClaimReturnsBusinessCode() {
        when(voucherService.getById(10L)).thenReturn(voucher(10L, 0, 1));
        when(userVoucherMapper.insert(any(UserVoucher.class))).thenThrow(new DuplicateKeyException("uk"));

        InternalApiException error = assertThrows(InternalApiException.class,
                () -> service.claim(1L, 10L));
        assertEquals(InternalErrorCode.VOUCHER_ALREADY_CLAIMED, error.getCode());
    }

    @Test
    void seckillVoucherCannotBeClaimedAsOrdinary() {
        when(voucherService.getById(10L)).thenReturn(voucher(10L, 1, 1));

        InternalApiException error = assertThrows(InternalApiException.class,
                () -> service.claim(1L, 10L));
        assertEquals(InternalErrorCode.VOUCHER_IS_SECKILL, error.getCode());
    }

    @Test
    void missingOrDisabledVoucherIsRejected() {
        when(voucherService.getById(10L)).thenReturn(null);
        assertEquals(InternalErrorCode.VOUCHER_NOT_FOUND,
                assertThrows(InternalApiException.class, () -> service.claim(1L, 10L)).getCode());

        when(voucherService.getById(11L)).thenReturn(voucher(11L, 0, 2));
        assertEquals(InternalErrorCode.VOUCHER_NOT_FOUND,
                assertThrows(InternalApiException.class, () -> service.claim(1L, 11L)).getCode());
    }

    private Voucher voucher(Long id, int type, int status) {
        Voucher voucher = new Voucher();
        voucher.setId(id);
        voucher.setType(type);
        voucher.setStatus(status);
        return voucher;
    }
}
