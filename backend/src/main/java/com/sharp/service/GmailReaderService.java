package com.sharp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sharp.dto.MailMessageDto;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.FetchProfile;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessageRemovedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Gmail 邮件取件。两种认证方式，最终都走 imap.gmail.com 读信（Gmail 的 IMAP OAuth 正常可用，
 * 无 Outlook 那种服务端回归）：
 * 1) OAuth：refreshToken + clientId + clientSecret → Google OAuth2 换 access_token → IMAP(XOAUTH2)
 * 2) 应用专用密码：邮箱 + 16 位 app password → IMAP LOGIN
 * 只读，不改动/删除邮件。
 */
@Service
public class GmailReaderService {

    private static final int MAX_PREFETCH_MESSAGE_BYTES = 256 * 1024;
    private static final int MAX_PREFETCH_FOLDER_BYTES = 1024 * 1024;
    private static final int BODY_FETCH_BLOCK_BYTES = 64 * 1024;

    @Value("${gmail-reader.token-url}")
    private String tokenUrl;
    @Value("${gmail-reader.scope}")
    private String scope;
    @Value("${gmail-reader.imap-host}")
    private String imapHost;
    @Value("${gmail-reader.imap-port}")
    private int imapPort;
    @Value("${gmail-reader.spam-folder}")
    private String spamFolder;
    @Value("${gmail-reader.connect-timeout-ms}")
    private int connectTimeoutMs;
    @Value("${gmail-reader.read-timeout-ms}")
    private int readTimeoutMs;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 用 refresh_token 经 Google OAuth2 换 access_token。失败时把 Google 返回的错误原文抛出。 */
    public String getAccessToken(String clientId, String clientSecret, String refreshToken) {
        String form = "client_id=" + enc(clientId)
                + "&client_secret=" + enc(clientSecret)
                + "&grant_type=refresh_token"
                + "&refresh_token=" + enc(refreshToken)
                + (MailTextUtil.isBlank(scope) ? "" : "&scope=" + enc(scope));
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                    .build();
            HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl))
                    .timeout(Duration.ofMillis(readTimeoutMs))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode json = objectMapper.readTree(resp.body());
            if (resp.statusCode() == 200 && json.hasNonNull("access_token")) {
                return json.get("access_token").asText();
            }
            String err = json.hasNonNull("error_description")
                    ? json.get("error_description").asText()
                    : (json.hasNonNull("error") ? json.get("error").asText() : resp.body());
            throw new IllegalArgumentException("获取 Google access_token 失败：" + MailTextUtil.trim(err, 500));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("请求 Google 登录服务失败：" + e.getMessage());
        }
    }

    /**
     * IMAP(XOAUTH2) 读信：secret 传 access_token。
     * @param email 邮箱地址
     * @param accessToken Google OAuth access_token
     */
    public List<MailMessageDto> fetchByOAuth(String email, String accessToken, String folder, int limit) {
        return fetch(email, accessToken, true, folder, limit);
    }

    /**
     * IMAP 应用专用密码读信：secret 传 16 位 app password。
     * @param email 邮箱地址
     * @param appPassword 应用专用密码（非登录密码）
     */
    public List<MailMessageDto> fetchByAppPassword(String email, String appPassword, String folder, int limit) {
        return fetch(email, appPassword, false, folder, limit);
    }

    /** 用同样的 IMAP 登录流程验证应用专用密码，登录后立即关闭连接。 */
    public void verifyAppPassword(String email, String appPassword) {
        closeStore(connect(email, appPassword, false));
    }

    private Store connect(String email, String secret, boolean xoauth2) {
        Store store = null;
        boolean connected = false;
        try {
            store = createStore(xoauth2);
            store.connect(imapHost, imapPort, email, secret);
            connected = true;
            return store;
        } catch (AuthenticationFailedException e) {
            if (!xoauth2 && isAppPasswordRejection(e)) {
                throw new AppPasswordRejectedException();
            }
            throw new IllegalArgumentException(xoauth2
                    ? "Gmail 拒绝了 IMAP OAuth 登录，请检查授权"
                    : "Gmail 拒绝了 IMAP 登录，请检查账号的安全设置后重试");
        } catch (MessagingException e) {
            throw new IllegalArgumentException("无法连接 Gmail IMAP" + connectionDetail(e));
        } finally {
            if (!connected) {
                closeStore(store);
            }
        }
    }

    Store createStore(boolean xoauth2) throws MessagingException {
        Properties props = new Properties();
        props.put("mail.store.protocol", "imaps");
        props.put("mail.imaps.host", imapHost);
        props.put("mail.imaps.port", String.valueOf(imapPort));
        props.put("mail.imaps.ssl.enable", "true");
        props.put("mail.imaps.ssl.checkserveridentity", "true");
        props.put("mail.imaps.peek", "true");
        props.put("mail.imaps.fetchsize", String.valueOf(BODY_FETCH_BLOCK_BYTES));
        props.put("mail.imaps.connectiontimeout", String.valueOf(connectTimeoutMs));
        props.put("mail.imaps.timeout", String.valueOf(readTimeoutMs));
        props.put("mail.imaps.writetimeout", String.valueOf(readTimeoutMs));
        if (xoauth2) {
            props.put("mail.imaps.auth.mechanisms", "XOAUTH2");
            props.put("mail.imaps.auth.login.disable", "true");
            props.put("mail.imaps.auth.plain.disable", "true");
        }
        return Session.getInstance(props).getStore("imaps");
    }

    /** 连接 Gmail IMAP 并读取所选文件夹的最新邮件。 */
    private List<MailMessageDto> fetch(String email, String secret, boolean xoauth2, String folder, int limit) {
        String selection = MailTextUtil.isBlank(folder) ? "all" : folder.trim().toLowerCase(Locale.ROOT);
        boolean wantInbox = "inbox".equals(selection) || "all".equals(selection);
        boolean wantJunk = "junk".equals(selection) || "all".equals(selection);
        if (!wantInbox && !wantJunk) {
            throw new IllegalArgumentException("Gmail 邮件文件夹只支持收件箱和垃圾邮件");
        }
        int maxResults = Math.min(Math.max(limit, 1), 30);
        Store store = connect(email, secret, xoauth2);
        List<MailMessageDto> result = new ArrayList<>();
        try {
            if (wantInbox) {
                Folder inbox = store.getFolder("INBOX");
                if (inbox == null || !inbox.exists()) {
                    throw new IllegalArgumentException("Gmail IMAP 中找不到收件箱");
                }
                readFolder(inbox, "收件箱", maxResults, result);
            }
            if (wantJunk) {
                Folder spam = findSpam(store);
                if (spam != null) {
                    readFolder(spam, "垃圾箱", maxResults, result);
                } else if (!wantInbox) {
                    throw new IllegalArgumentException("Gmail IMAP 中找不到垃圾邮件文件夹");
                }
            }
            return result.stream()
                    .sorted(Comparator.comparing(GmailReaderService::receivedAt).reversed())
                    .limit(maxResults)
                    .toList();
        } catch (MessagingException e) {
            throw new IllegalArgumentException("无法获取 Gmail IMAP 文件夹" + connectionDetail(e));
        } finally {
            closeStore(store);
        }
    }

    private Folder findSpam(Store store) throws MessagingException {
        Folder configured = store.getFolder(spamFolder);
        if (configured != null && configured.exists()) {
            return configured;
        }
        for (Folder folder : store.getDefaultFolder().list("*")) {
            if (folder instanceof IMAPFolder imapFolder) {
                for (String attribute : imapFolder.getAttributes()) {
                    if ("\\Junk".equalsIgnoreCase(attribute)) {
                        return folder;
                    }
                }
            }
        }
        return null;
    }

    /** 只读打开文件夹，跳过取件期间已删除的单封邮件。 */
    private void readFolder(Folder box, String label, int limit, List<MailMessageDto> out) {
        try {
            box.open(Folder.READ_ONLY);
            int total = box.getMessageCount();
            if (total <= 0) {
                return;
            }
            int start = Math.max(1, total - limit + 1);
            Message[] msgs = box.getMessages(start, total);
            // Angus 的 ENVELOPE 请求也会返回接收时间和 RFC822.SIZE。
            FetchProfile fp = new FetchProfile();
            fp.add(FetchProfile.Item.ENVELOPE);
            fp.add(FetchProfile.Item.CONTENT_INFO);
            fp.add(IMAPFolder.FetchProfileItem.HEADERS);
            box.fetch(msgs, fp);
            prefetchSmallMessages(box, msgs);
            // getMessages 按邮件号升序（旧→新），倒序成新→旧
            for (int i = msgs.length - 1; i >= 0; i--) {
                Message message = msgs[i];
                try {
                    Date date = message.getReceivedDate();
                    if (date == null) {
                        date = message.getSentDate();
                    }
                    out.add(GmailMessageParser.toMessage(message, label, date == null ? null : date.toInstant()));
                } catch (MessageRemovedException ignore) {
                    // 邮件在获取列表后被删除。
                }
            }
        } catch (MessagingException | IOException e) {
            throw new IllegalArgumentException("读取 Gmail " + label + "失败" + connectionDetail(e));
        } finally {
            if (box.isOpen()) {
                try {
                    box.close(false);
                } catch (MessagingException ignore) {
                    // 忽略关闭异常
                }
            }
        }
    }

    private static void prefetchSmallMessages(Folder box, Message[] messages) throws MessagingException {
        int remainingBytes = MAX_PREFETCH_FOLDER_BYTES;
        List<Message> smallMessages = new ArrayList<>();
        for (int i = messages.length - 1; i >= 0; i--) {
            Message message = messages[i];
            try {
                int size = message.getSize();
                if (size > 0 && size <= MAX_PREFETCH_MESSAGE_BYTES && size <= remainingBytes) {
                    smallMessages.add(message);
                    remainingBytes -= size;
                }
            } catch (MessageRemovedException ignore) {
                // 邮件在获取列表后被删除。
            }
        }
        if (!smallMessages.isEmpty()) {
            // BODY.PEEK[] 缓存整封小邮件。大邮件仍按 MIME 部分读取，避免下载附件。
            FetchProfile body = new FetchProfile();
            body.add(IMAPFolder.FetchProfileItem.MESSAGE);
            box.fetch(smallMessages.toArray(Message[]::new), body);
        }
    }

    private static void closeStore(Store store) {
        if (store != null) {
            try {
                store.close();
            } catch (MessagingException ignore) {
                // 关闭失败不影响已完成的验证或取件。
            }
        }
    }

    private static Instant receivedAt(MailMessageDto message) {
        return message.getDate() == null ? Instant.MIN : Instant.parse(message.getDate());
    }

    private static boolean isAppPasswordRejection(AuthenticationFailedException exception) {
        String response = exception.getMessage();
        if (response == null) {
            return false;
        }
        String lower = response.toLowerCase(Locale.ROOT);
        return lower.contains("[authenticationfailed]") || lower.contains("invalid credentials")
                || lower.contains("application-specific password required")
                || lower.contains("username and password not accepted");
    }

    private static String connectionDetail(Exception exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException) {
                return "，连接超时";
            }
            if (cause instanceof SSLException) {
                return "，TLS 连接或证书校验失败";
            }
            if (cause instanceof UnknownHostException || cause instanceof ConnectException) {
                return "，请检查到 Gmail 的网络连接";
            }
        }
        return "，请稍后重试";
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    public static final class AppPasswordRejectedException extends IllegalArgumentException {
        public AppPasswordRejectedException() {
            super("Gmail 拒绝了应用专用密码，请确认邮箱地址或重新生成应用专用密码");
        }
    }
}
