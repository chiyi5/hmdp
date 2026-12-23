package com.hmdp.service.impl;

import cn.hutool.core.util.RandomUtil;
import cn.hutool.core.util.IdUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.LoginResultDTO;
import com.hmdp.dto.Result;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.DeviceSessionService;
import com.hmdp.utils.JwtUtil;
import com.hmdp.utils.RegexUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import javax.servlet.http.HttpSession;

import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.RedisConstants.*;
import static com.hmdp.utils.SystemConstants.USER_NICK_NAME_PREFIX;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */

@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;

    @Resource
    private JwtUtil jwtUtil;

    @Resource
    private DeviceSessionService deviceSessionService;


    @Override
    public Result sendCode(String phone, HttpSession session) {
        //验证手机号
        if (RegexUtils.isPhoneInvalid(phone)) {
            //不符合返回错误信息
            return Result.fail("手机号格式错误");
        }

        //符合，生成验证码
        String code = RandomUtil.randomNumbers(6);

        //保存验证码到redis中
        stringRedisTemplate.opsForValue().set(LOGIN_CODE_KEY+ phone,code,LOGIN_CODE_TTL, TimeUnit.MINUTES);

        //发送验证码
        log.debug("发送短信验证码成功，验证码：{}",code);

        //返回ok
        return Result.ok();

    }


    @Override
    public Result login(LoginFormDTO loginForm, HttpSession session) {
        //验证手机号
        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {
            //不符合返回错误信息
            return Result.fail("手机号格式错误");
        }

        //从redis中获取验证码并验证验证码
        Object cacheCode = stringRedisTemplate.opsForValue().get(LOGIN_CODE_KEY + phone);
        String code = loginForm.getCode();
        if(cacheCode == null || !cacheCode.toString().equals(code)){
            //不一致，报错
            return Result.fail("验证码错误");
        }
        // 验证码一次性使用，验证通过后立即销毁防重放
        stringRedisTemplate.delete(LOGIN_CODE_KEY + phone);

        //一致，根据手机号查询用户
        User user = query().eq("phone",phone).one();

        //判断用户是否存在

        if(user == null){
            //不存在,创建新用户并保存到数据库
           user = createUserWithPhone(phone);
        }

        //保存用户信息到redis中
        // 生成设备号（客户端可传，缺省则生成）
        String deviceId = StrUtil.isBlank(loginForm.getDeviceId())
                ? IdUtil.fastSimpleUUID() : loginForm.getDeviceId();

        // 登记设备，限制同一账号最多 3 台设备同时在线
        deviceSessionService.registerDevice(String.valueOf(user.getId()), deviceId);

        // 签发 RS256 双 token
        String accessToken = jwtUtil.createAccessToken(user.getId(), deviceId, user.getNickName(), user.getIcon());
        String refreshToken = jwtUtil.createRefreshToken(user.getId(), deviceId, user.getNickName(), user.getIcon());

        LoginResultDTO dto = new LoginResultDTO();
        dto.setAccessToken(accessToken);
        dto.setRefreshToken(refreshToken);
        dto.setUserId(user.getId());
        dto.setNickName(user.getNickName());
        dto.setIcon(user.getIcon());
        dto.setDeviceId(deviceId);

        return Result.ok(dto);
    }

    @Override
    public Result refresh(String refreshToken) {
        JwtUtil.Claims claims = jwtUtil.parse(refreshToken);
        if (claims == null || !jwtUtil.isRefresh(claims)
                || deviceSessionService.isBlacklisted(claims.getJti())) {
            return Result.fail("登录已过期，请重新登录");
        }
        if (!deviceSessionService.isDeviceActive(String.valueOf(claims.getUserId()), claims.getDeviceId())) {
            return Result.fail("设备已下线");
        }

        // Refresh Token Rotation：旧刷新令牌单次消费后立即拉黑，防止泄露重放
        deviceSessionService.blacklist(claims.getJti(), JwtUtil.REFRESH_TTL_SECONDS);

        // 续签：签发新的 access + refresh
        String newAccess = jwtUtil.createAccessToken(
                claims.getUserId(), claims.getDeviceId(), claims.getNickName(), claims.getIcon());
        String newRefresh = jwtUtil.createRefreshToken(
                claims.getUserId(), claims.getDeviceId(), claims.getNickName(), claims.getIcon());
        deviceSessionService.refreshToken(String.valueOf(claims.getUserId()), claims.getDeviceId());

        LoginResultDTO dto = new LoginResultDTO();
        dto.setAccessToken(newAccess);
        dto.setRefreshToken(newRefresh);
        dto.setUserId(claims.getUserId());
        dto.setNickName(claims.getNickName());
        dto.setIcon(claims.getIcon());
        dto.setDeviceId(claims.getDeviceId());
        return Result.ok(dto);
    }

    @Override
    public Result logout(String accessToken) {
        JwtUtil.Claims claims = jwtUtil.parse(accessToken);
        if (claims != null && jwtUtil.isAccess(claims)) {
            // 主动失效：access token jti 加入黑名单
            deviceSessionService.blacklist(claims.getJti(), JwtUtil.ACCESS_TTL_SECONDS);
            // 移除设备在线记录
            deviceSessionService.removeDevice(String.valueOf(claims.getUserId()), claims.getDeviceId());
        }
        return Result.ok();
    }


    private User createUserWithPhone(String phone) {

        User user = new User();
        user.setPhone(phone);
        user.setNickName(USER_NICK_NAME_PREFIX + RandomUtil.randomString(10));
        save(user);
        return user;
    }
}
