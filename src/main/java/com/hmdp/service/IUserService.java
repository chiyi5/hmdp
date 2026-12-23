package com.hmdp.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.entity.User;

import javax.servlet.http.HttpSession;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IUserService extends IService<User> {

    Result sendCode(String phone, HttpSession session);

    Result login(LoginFormDTO loginForm, HttpSession session);

    /** 通过 refresh token 无感续签，返回新的 access + refresh token。 */
    Result refresh(String refreshToken);

    /** 登出：将当前 access token 的 jti 加入黑名单，并移除设备在线记录。 */
    Result logout(String accessToken);
}
