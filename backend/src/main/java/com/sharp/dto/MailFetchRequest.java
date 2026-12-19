package com.sharp.dto;

import lombok.Data;
import lombok.ToString;

/**
 * 邮件取件请求。凭据来源：
 * 1) 直接传字段（见下）；
 * 2) 传 accountId，从已入库账号里取对应字段。
 * 3) 传 connectionId，使用当前用户的 Google 授权连接。
 *
 * provider 决定走哪套取件逻辑：
 * - outlook：refreshToken + clientId + email（Graph 读信）
 * - gmail + authMode=oauth：refreshToken + clientId + clientSecret + email（IMAP XOAUTH2）
 * - gmail + authMode=password：email + password（应用专用密码，IMAP LOGIN）
 * - gmail + authMode=google：connectionId（Gmail API 只读取件）
 * - 012e：extraUrl（取件链接，GET 即返回最新邮件 HTML）
 */
@Data
public class MailFetchRequest {

    /** 已入库账号 id（传了则优先按此取凭据，并按其 emailType 决定 provider） */
    private Long accountId;

    /** 邮箱服务商：outlook / gmail / 012e，默认 outlook（向后兼容） */
    private String provider;

    /** Gmail 认证方式：google / oauth / password，默认 oauth。 */
    private String authMode;

    /** Google 授权完成后返回的 Gmail 连接 ID。 */
    @ToString.Exclude
    private String connectionId;

    /** 邮箱地址 */
    private String email;

    /** refresh token（outlook / gmail-oauth） */
    private String refreshToken;

    /** client id（outlook / gmail-oauth） */
    private String clientId;

    /** client secret（gmail-oauth，Google 换 token 必需） */
    private String clientSecret;

    /** 应用专用密码（gmail-password） */
    @ToString.Exclude
    private String password;

    /** 手动使用应用专用密码取件成功后，为当前 Sharp 用户保存 Gmail 连接。 */
    private Boolean saveGmailAccount;

    /** 取件链接（012e） */
    private String extraUrl;

    /** 要读取的文件夹：inbox / junk / all，默认 all */
    private String folder;

    /** 拉取条数，默认 10，上限 30 */
    private Integer limit;
}
