package com.sharp.service;

import com.sharp.dto.MailMessageDto;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.FetchProfile;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessageRemovedException;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.IMAPStore;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class GmailReaderServiceTest {

    @Test
    void verifiesLoginWithoutOpeningAnyMailboxAndClosesConnection() {
        LoginStore store = new LoginStore(null);

        reader(store).verifyAppPassword("example@gmail.com", "sample-app-password");

        assertTrue(store.loginAttempted);
        assertTrue(store.closed);
    }

    @Test
    void reportsAnExplicitGmailCredentialRejectionSeparately() {
        LoginStore store = new LoginStore(new AuthenticationFailedException(
                "[AUTHENTICATIONFAILED] Invalid credentials (Failure)"));

        assertThrows(GmailReaderService.AppPasswordRejectedException.class,
                () -> reader(store).fetchByAppPassword("example@gmail.com", "sample-app-password", "inbox", 1));
        assertTrue(store.closed);
    }

    @Test
    void doesNotTreatTimeOutOrTemporaryRejectionAsInvalidPassword() {
        LoginStore timeout = new LoginStore(new MessagingException("upstream data", new SocketTimeoutException()));
        IllegalArgumentException networkError = assertThrows(IllegalArgumentException.class,
                () -> reader(timeout).verifyAppPassword("example@gmail.com", "sample-app-password"));
        assertEquals("无法连接 Gmail IMAP，连接超时", networkError.getMessage());
        assertTrue(timeout.closed);

        LoginStore rateLimit = new LoginStore(new AuthenticationFailedException("[UNAVAILABLE] Try again later"));
        IllegalArgumentException temporaryError = assertThrows(IllegalArgumentException.class,
                () -> reader(rateLimit).verifyAppPassword("example@gmail.com", "sample-app-password"));
        assertEquals(IllegalArgumentException.class, temporaryError.getClass());
        assertTrue(rateLimit.closed);
    }

    @Test
    void batchesSmallMessagesWithinBudgetAndStillReadsLargeMessages() throws MessagingException {
        int maxSmallSize = 256 * 1024;
        Message tooLarge = message(8 * 1024 * 1024, "Verification code: 012345");
        Message overBudget = message(maxSmallSize, "Older mail");
        Message recent1 = message(maxSmallSize, "First");
        Message recent2 = message(maxSmallSize, "Second");
        Message recent3 = message(maxSmallSize, "Third");
        Message recent4 = message(maxSmallSize, "Fourth");
        Message removed = new MimeMessage(Session.getInstance(new Properties())) {
            @Override
            public int getSize() throws MessagingException {
                throw new MessageRemovedException();
            }

            @Override
            public Date getReceivedDate() throws MessagingException {
                throw new MessageRemovedException();
            }
        };
        InboxFolder inbox = new InboxFolder(tooLarge, overBudget, recent1, recent2, recent3, recent4, removed);

        List<MailMessageDto> messages = reader(new LoginStore(null, inbox))
                .fetchByAppPassword("example@gmail.com", "sample-app-password", "inbox", 7);

        assertEquals(List.of(List.of(recent4, recent3, recent2, recent1)), inbox.bodyBatches);
        assertEquals(6, messages.size());
        assertTrue(messages.stream().anyMatch(message -> "012345".equals(message.getVerifyCode())));
    }

    private static Message message(int size, String body) throws MessagingException {
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties())) {
            @Override
            public int getSize() {
                return size;
            }
        };
        message.setText(body);
        message.saveChanges();
        return message;
    }

    private static GmailReaderService reader(Store store) {
        return new GmailReaderService() {
            @Override
            Store createStore(boolean xoauth2) {
                assertFalse(xoauth2);
                return store;
            }
        };
    }

    private static final class InboxFolder extends IMAPFolder {
        private final Message[] messages;
        private final List<List<Message>> bodyBatches = new ArrayList<>();
        private boolean opened;

        private InboxFolder(Message... messages) {
            super("INBOX", '/', new IMAPStore(Session.getInstance(new Properties()), null), false);
            this.messages = messages;
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public void open(int mode) {
            assertEquals(READ_ONLY, mode);
            opened = true;
        }

        @Override
        public boolean isOpen() {
            return opened;
        }

        @Override
        public void close(boolean expunge) {
            assertFalse(expunge);
            opened = false;
        }

        @Override
        public int getMessageCount() {
            return messages.length;
        }

        @Override
        public Message[] getMessages(int first, int last) {
            assertEquals(1, first);
            assertEquals(messages.length, last);
            return messages;
        }

        @Override
        public void fetch(Message[] selectedMessages, FetchProfile profile) {
            if (profile.contains(FetchProfileItem.MESSAGE)) {
                bodyBatches.add(List.of(selectedMessages));
            }
        }
    }

    private static final class LoginStore extends Store {
        private final MessagingException failure;
        private final Folder folder;
        private boolean loginAttempted;
        private boolean closed;

        private LoginStore(MessagingException failure) {
            this(failure, null);
        }

        private LoginStore(MessagingException failure, Folder folder) {
            super(Session.getInstance(new Properties()), null);
            this.failure = failure;
            this.folder = folder;
        }

        @Override
        public void connect(String host, int port, String user, String password) throws MessagingException {
            assertEquals("example@gmail.com", user);
            assertEquals("sample-app-password", password);
            loginAttempted = true;
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public Folder getDefaultFolder() {
            throw new AssertionError("Verification must not open a mailbox");
        }

        @Override
        public Folder getFolder(String name) {
            if (folder == null) {
                throw new AssertionError("Verification or failed authentication must not open a mailbox");
            }
            assertEquals("INBOX", name);
            return folder;
        }

        @Override
        public Folder getFolder(jakarta.mail.URLName url) {
            throw new AssertionError("Verification must not open a mailbox");
        }
    }
}
