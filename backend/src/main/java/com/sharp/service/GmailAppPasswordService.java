package com.sharp.service;

import com.sharp.common.CurrentUser;
import com.sharp.dto.MailMessageDto;
import com.sharp.entity.EmailAccount;
import com.sharp.repository.EmailAccountRepository;
import com.sharp.service.GmailAppPasswordStore.Binding;
import com.sharp.service.GmailReaderService.AppPasswordRejectedException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

/** 管理当前 Sharp 用户为已存 Gmail 邮箱单独绑定的应用专用密码。 */
@Service
public class GmailAppPasswordService {
    private static final Pattern APP_PASSWORD = Pattern.compile("[A-Za-z0-9]{16}");
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final String CONNECTION_REQUIRED = "Gmail 尚未连接，请绑定应用专用密码";

    private final EmailAccountRepository accountRepository;
    private final GmailReaderService gmailReaderService;
    private final GmailAppPasswordStore bindingStore;
    private final ConcurrentMap<AccountKey, Object> bindAttempts = new ConcurrentHashMap<>();

    public GmailAppPasswordService(EmailAccountRepository accountRepository, GmailReaderService gmailReaderService,
                                   GmailAppPasswordStore bindingStore) {
        this.accountRepository = accountRepository;
        this.gmailReaderService = gmailReaderService;
        this.bindingStore = bindingStore;
    }

    public List<AccountChoice> findAccounts(String keyword) {
        currentUser();
        return accountRepository.searchGmailMetadata(keyword == null ? "" : keyword.strip(), PageRequest.of(0, 20))
                .stream().map(account -> new AccountChoice(account.getId(), account.getEmail())).toList();
    }

    public ConnectionStatus status(long accountId) {
        AccountKey key = new AccountKey(currentUser(), accountId);
        return new ConnectionStatus(activeBinding(key) != null);
    }

    public ConnectionStatus bind(long accountId, String appPassword) {
        AccountKey key = new AccountKey(currentUser(), accountId);
        String password = normalizePassword(appPassword);
        Object attempt = new Object();
        bindAttempts.put(key, attempt);
        try {
            String email = accountEmail(accountId);
            if (email == null) {
                throw new IllegalArgumentException("找不到有效的已存 Gmail 账号");
            }
            gmailReaderService.verifyAppPassword(email, password);
            completeBinding(key, attempt, email, password);
            return new ConnectionStatus(true);
        } catch (AppPasswordRejectedException e) {
            throw new GmailConnectionException("Gmail 拒绝了应用专用密码。请确认选中的邮箱就是生成该密码的 Google 账号，然后重新验证。");
        } finally {
            bindAttempts.remove(key, attempt);
        }
    }

    public List<MailMessageDto> fetchAndSave(String address, String appPassword, String folder, int limit) {
        String user = currentUser();
        String email = normalizeEmail(address);
        if (email == null || email.length() > 255) {
            throw new IllegalArgumentException("请输入有效的 Gmail 邮箱地址");
        }
        String password = normalizePassword(appPassword);
        Long accountId = findAccountId(email);
        AccountKey existingKey = accountId == null ? null : new AccountKey(user, accountId);
        Object attempt = new Object();
        if (existingKey != null) {
            bindAttempts.put(existingKey, attempt);
        }
        try {
            List<MailMessageDto> messages = gmailReaderService.fetchByAppPassword(email, password, folder, limit);
            if (existingKey != null) {
                completeBinding(existingKey, attempt, email, password);
            } else {
                completeBinding(new AccountKey(user, findOrCreateAccount(email, user)), null, email, password);
            }
            return messages;
        } finally {
            if (existingKey != null) {
                bindAttempts.remove(existingKey, attempt);
            }
        }
    }

    private synchronized long findOrCreateAccount(String email, String user) {
        Long accountId = findAccountId(email);
        if (accountId != null) {
            return accountId;
        }
        EmailAccount account = new EmailAccount();
        account.setEmailType("gmail");
        account.setEmail(email);
        account.setCreatedBy(user);
        return accountRepository.save(account).getId();
    }

    private Long findAccountId(String email) {
        for (EmailAccountRepository.GmailAccountMetadata account : accountRepository.findGmailMetadataByEmail(email)) {
            if (email.equals(normalizeEmail(account.getEmail()))) {
                return account.getId();
            }
        }
        return null;
    }

    private void completeBinding(AccountKey key, Object attempt, String email, String password) {
        bindAttempts.compute(key, (ignored, current) -> {
            if (current != attempt) {
                throw new GmailConnectionException("Gmail 绑定已取消或更新，请重新查看连接状态");
            }
            if (!email.equals(accountEmail(key.accountId()))) {
                throw new GmailConnectionException("已存 Gmail 地址已改变，请重新绑定");
            }
            bindingStore.save(key.user(), key.accountId(), email, password);
            return null;
        });
    }

    public List<MailMessageDto> fetch(long accountId, String folder, int limit) {
        AccountKey key = new AccountKey(currentUser(), accountId);
        Binding binding = activeBinding(key);
        if (binding == null) {
            throw new GmailConnectionException(CONNECTION_REQUIRED);
        }
        try {
            List<MailMessageDto> messages =
                    gmailReaderService.fetchByAppPassword(binding.email(), binding.password(), folder, limit);
            if (!isActiveBinding(key, binding)) {
                throw new GmailConnectionException("Gmail 连接已更新，请重新取件");
            }
            return messages;
        } catch (AppPasswordRejectedException e) {
            boolean deleted = bindingStore.delete(key.user(), accountId, binding);
            throw new GmailConnectionException(deleted
                    ? "Gmail 应用专用密码已失效，请重新绑定"
                    : "Gmail 连接已更新，请重新取件");
        }
    }

    public void disconnect(long accountId) {
        AccountKey key = new AccountKey(currentUser(), accountId);
        bindAttempts.compute(key, (ignored, current) -> {
            bindingStore.delete(key.user(), accountId);
            return null;
        });
    }

    private Binding activeBinding(AccountKey key) {
        Binding binding = bindingStore.load(key.user(), key.accountId()).orElse(null);
        return binding != null && isActiveBinding(key, binding) ? binding : null;
    }

    private boolean isActiveBinding(AccountKey key, Binding binding) {
        if (!binding.email().equals(accountEmail(key.accountId()))) {
            bindingStore.delete(key.user(), key.accountId(), binding);
            return false;
        }
        return bindingStore.isCurrent(key.user(), key.accountId(), binding);
    }

    private String accountEmail(long accountId) {
        return accountRepository.findGmailMetadata(accountId)
                .map(EmailAccountRepository.GmailAccountMetadata::getEmail)
                .map(GmailAppPasswordService::normalizeEmail)
                .orElse(null);
    }

    private static String normalizeEmail(String address) {
        String email = address == null ? "" : address.strip().toLowerCase(Locale.ROOT);
        return EMAIL.matcher(email).matches() ? email : null;
    }

    private static String normalizePassword(String appPassword) {
        String password = appPassword == null ? "" : appPassword.replaceAll("(?U)\\s+", "");
        if (!APP_PASSWORD.matcher(password).matches()) {
            throw new IllegalArgumentException("请输入 16 位 Gmail 应用专用密码");
        }
        return password;
    }

    private static String currentUser() {
        String user = CurrentUser.get();
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("请先登录 Sharp");
        }
        return user;
    }

    public record AccountChoice(Long id, String email) {
    }

    public record ConnectionStatus(boolean connected) {
    }

    private record AccountKey(String user, long accountId) {
    }
}
