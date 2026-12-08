package com.sharp.service;

import com.sharp.dto.MailFetchRequest;
import com.sharp.dto.MailMessageDto;
import com.sharp.entity.EmailAccount;
import com.sharp.repository.EmailAccountRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 按邮箱服务商和认证方式分发取件请求，统一凭据校验。
 * 原先这套逻辑是 MailController 的私有方法，Apple 的倒推接码也要用，故抽成服务。
 */
@Service
public class MailFetchService {

    /** clientId 合法性校验：标准 GUID。 */
    private static final Pattern GUID = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final MailReaderService mailReaderService;
    private final GmailReaderService gmailReaderService;
    private final GmailAppPasswordService gmailAppPasswordService;
    private final GmailOAuthService gmailOAuthService;
    private final GmailApiReaderService gmailApiReaderService;
    private final Mail012eService mail012eService;
    private final EmailAccountRepository accountRepository;

    @Value("${mail-reader.default-client-id:}")
    private String defaultClientId;

    public MailFetchService(MailReaderService mailReaderService,
                            GmailReaderService gmailReaderService,
                            GmailAppPasswordService gmailAppPasswordService,
                            GmailOAuthService gmailOAuthService,
                            GmailApiReaderService gmailApiReaderService,
                            Mail012eService mail012eService,
                            EmailAccountRepository accountRepository) {
        this.mailReaderService = mailReaderService;
        this.gmailReaderService = gmailReaderService;
        this.gmailAppPasswordService = gmailAppPasswordService;
        this.gmailOAuthService = gmailOAuthService;
        this.gmailApiReaderService = gmailApiReaderService;
        this.mail012eService = mail012eService;
        this.accountRepository = accountRepository;
    }

    /** 使用 Google 授权连接、已入库账号或请求提供的凭据取件。 */
    public List<MailMessageDto> fetchByRequest(MailFetchRequest req) {
        int limit = req.getLimit() == null ? 10 : Math.min(Math.max(req.getLimit(), 1), 30);
        String folder = isBlank(req.getFolder()) ? "all" : req.getFolder();
        if (Boolean.TRUE.equals(req.getSaveGmailAccount())) {
            if (!"gmail".equals(normalizeProvider(req.getProvider())) || !"password".equalsIgnoreCase(req.getAuthMode())
                    || req.getAccountId() != null || !isBlank(req.getConnectionId())) {
                throw new IllegalArgumentException("只有手动输入 Gmail 应用专用密码才能保存连接");
            }
            return gmailAppPasswordService.fetchAndSave(req.getEmail(), req.getPassword(), folder, limit);
        }
        if ("google".equalsIgnoreCase(req.getAuthMode())) {
            if (!"gmail".equals(normalizeProvider(req.getProvider())) || req.getAccountId() != null) {
                throw new IllegalArgumentException("Google 授权取件需要使用 Gmail 授权连接");
            }
            String accessToken = gmailOAuthService.requireAccessToken(req.getConnectionId());
            return gmailApiReaderService.fetch(accessToken, folder, limit);
        }
        if (req.getAccountId() != null) {
            return fetchFromAccount(req, folder, limit);
        }
        return fetch(fromRequest(req), folder, limit);
    }

    /** 用已入库的账号取件（Apple 倒推接码走这个）。 */
    public List<MailMessageDto> fetchByAccount(EmailAccount acc, String folder, int limit) {
        Creds c = credsOf(acc, null, null);
        return fetch(c, isBlank(folder) ? "all" : folder, Math.min(Math.max(limit, 1), 30));
    }

    private List<MailMessageDto> fetch(Creds c, String folder, int limit) {
        return switch (c.provider) {
            case "gmail" -> fetchGmail(c, folder, limit);
            case "012e" -> mail012eService.fetch(c.extraUrl);
            default -> fetchOutlook(c, folder, limit);
        };
    }

    /** Outlook：refreshToken + clientId → Graph。clientId 非法则回退到默认公共 client。 */
    private List<MailMessageDto> fetchOutlook(Creds c, String folder, int limit) {
        String clientId = normalizeClientId(c.clientId);
        if (isBlank(c.email) || isBlank(c.refreshToken) || isBlank(clientId)) {
            throw new IllegalArgumentException("Outlook 取件需 email、refreshToken、clientId（或传有效的 accountId）");
        }
        String accessToken = mailReaderService.getAccessToken(clientId, c.refreshToken);
        return mailReaderService.fetch(c.email, accessToken, folder, limit);
    }

    /** Gmail：oauth（refreshToken+clientId+clientSecret）或 password（应用专用密码）。 */
    private List<MailMessageDto> fetchGmail(Creds c, String folder, int limit) {
        boolean password = "password".equalsIgnoreCase(c.authMode);
        if (password) {
            if (isBlank(c.email) || isBlank(c.password)) {
                throw new IllegalArgumentException("Gmail 应用专用密码方式需 email 与 password（16 位 app password）");
            }
            return gmailReaderService.fetchByAppPassword(c.email, c.password.replaceAll("(?U)\\s+", ""), folder, limit);
        }
        if (isBlank(c.email) || isBlank(c.refreshToken) || isBlank(c.clientId) || isBlank(c.clientSecret)) {
            throw new IllegalArgumentException("Gmail OAuth 方式需 email、refreshToken、clientId、clientSecret");
        }
        String accessToken = gmailReaderService.getAccessToken(c.clientId, c.clientSecret, c.refreshToken);
        return gmailReaderService.fetchByOAuth(c.email, accessToken, folder, limit);
    }

    /** clientId 是合法 GUID 就用它，否则（缺失/误存说明文字）回退到配置的默认公共 clientId。 */
    private String normalizeClientId(String clientId) {
        if (clientId != null && GUID.matcher(clientId.trim()).matches()) {
            return clientId.trim();
        }
        return defaultClientId == null ? "" : defaultClientId.trim();
    }

    /** 已存 Gmail 的应用专用密码由每个登录用户单独绑定。 */
    private List<MailMessageDto> fetchFromAccount(MailFetchRequest req, String folder, int limit) {
        boolean bindingMode = isBlank(req.getAuthMode()) || "password".equalsIgnoreCase(req.getAuthMode());
        if (bindingMode && "gmail".equals(normalizeProvider(req.getProvider()))) {
            return gmailAppPasswordService.fetch(req.getAccountId(), folder, limit);
        }
        EmailAccount acc = accountRepository.findById(req.getAccountId())
                .orElseThrow(() -> new IllegalArgumentException("账号不存在：" + req.getAccountId()));
        if (bindingMode && "gmail".equals(normalizeProvider(acc.getEmailType()))) {
            return gmailAppPasswordService.fetch(req.getAccountId(), folder, limit);
        }
        return fetch(credsOf(acc, req.getClientSecret(), req.getAuthMode()), folder, limit);
    }

    private Creds credsOf(EmailAccount acc, String clientSecret, String authMode) {
        Creds c = new Creds();
        c.provider = normalizeProvider(acc.getEmailType());
        c.email = acc.getEmail();
        c.refreshToken = acc.getRefreshToken();
        c.clientId = acc.getClientId();
        c.clientSecret = clientSecret;            // 库中暂无独立列，允许请求补充
        c.password = acc.getPassword();
        c.extraUrl = acc.getExtraUrl();           // 012e 取件链接
        // 认证方式：请求显式指定优先，否则据库中字段推断（有 refreshToken 走 oauth，否则应用专用密码）
        c.authMode = !isBlank(authMode) ? authMode
                : (isBlank(acc.getRefreshToken()) ? "password" : "oauth");
        return c;
    }

    /** 从请求体直接取凭据。 */
    private Creds fromRequest(MailFetchRequest req) {
        Creds c = new Creds();
        c.provider = normalizeProvider(req.getProvider());
        c.authMode = isBlank(req.getAuthMode()) ? "oauth" : req.getAuthMode();
        c.email = req.getEmail();
        c.refreshToken = req.getRefreshToken();
        c.clientId = req.getClientId();
        c.clientSecret = req.getClientSecret();
        c.password = req.getPassword();
        c.extraUrl = req.getExtraUrl();
        return c;
    }

    /** emailType/provider 归一：gmail→gmail，012e→012e，其余（含 outlook / 空）→ outlook。 */
    private static String normalizeProvider(String raw) {
        if (raw == null) {
            return "outlook";
        }
        String t = raw.trim().toLowerCase();
        if ("gmail".equals(t)) {
            return "gmail";
        }
        if ("012e".equals(t)) {
            return "012e";
        }
        return "outlook";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 归一化后的凭据。 */
    private static class Creds {
        String provider;
        String authMode;
        String email;
        String refreshToken;
        String clientId;
        String clientSecret;
        String password;
        String extraUrl;
    }
}
