package com.sharp.service;

import com.sharp.common.CurrentUser;
import com.sharp.dto.MailFetchRequest;
import com.sharp.dto.MailMessageDto;
import com.sharp.entity.EmailAccount;
import com.sharp.repository.EmailAccountRepository;
import com.sharp.repository.EmailAccountRepository.GmailAccountMetadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockMakers;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class GmailAppPasswordServiceTest {
    private static final long ACCOUNT_ID = 17L;
    private static final String EMAIL = "alice@example.com";
    private static final String PASSWORD = "abcdefghijklmnop";
    private final EmailAccountRepository accounts = mock(EmailAccountRepository.class, withSettings().mockMaker(MockMakers.SUBCLASS));
    private final GmailReaderService gmail = mock(GmailReaderService.class, withSettings().mockMaker(MockMakers.SUBCLASS));
    @TempDir
    Path directory;
    private GmailAppPasswordService service;

    @BeforeEach
    void start() {
        service = startService();
    }

    @AfterEach
    void close() {
        CurrentUser.clear();
    }

    @Test
    void verifiesAndRestoresBindingOnlyForTheSharpUserAcrossRestarts() {
        setEmail(" Alice@EXAMPLE.COM ");
        CurrentUser.set("alice");
        assertThrows(IllegalArgumentException.class, () -> service.bind(ACCOUNT_ID, "ordinary-password"));
        assertTrue(service.bind(ACCOUNT_ID, "abcd efgh\tijkl mnop").connected());
        verify(gmail).verifyAppPassword(EMAIL, PASSWORD);

        GmailAppPasswordService restarted = startService();
        CurrentUser.set("bob");
        assertFalse(restarted.status(ACCOUNT_ID).connected());
        assertThrows(GmailConnectionException.class, () -> restarted.fetch(ACCOUNT_ID, "inbox", 3));
        restarted.disconnect(ACCOUNT_ID);

        CurrentUser.set("alice");
        MailMessageDto message = new MailMessageDto();
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3)).thenReturn(List.of(message));
        assertTrue(restarted.status(ACCOUNT_ID).connected());
        assertEquals(List.of(message), restarted.fetch(ACCOUNT_ID, "inbox", 3));

        restarted.disconnect(ACCOUNT_ID);
        assertFalse(startService().status(ACCOUNT_ID).connected());
    }

    @Test
    void invalidatesAnAddressChangeAndARejectedPassword() {
        setEmail(EMAIL);
        CurrentUser.set("alice");
        service.bind(ACCOUNT_ID, PASSWORD);

        setEmail("changed@example.com");
        assertThrows(GmailConnectionException.class, () -> service.fetch(ACCOUNT_ID, "all", 4));
        setEmail(EMAIL);
        assertFalse(service.status(ACCOUNT_ID).connected());

        service.bind(ACCOUNT_ID, PASSWORD);
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "all", 4))
                .thenAnswer(invocation -> { throw new GmailReaderService.AppPasswordRejectedException(); });
        assertThrows(GmailConnectionException.class, () -> service.fetch(ACCOUNT_ID, "all", 4));
        assertFalse(service.status(ACCOUNT_ID).connected());
    }

    @Test
    void aPendingVerificationCannotRestoreADisconnectedBinding() {
        setEmail(EMAIL);
        CurrentUser.set("alice");
        doAnswer(invocation -> {
            service.disconnect(ACCOUNT_ID);
            return null;
        }).when(gmail).verifyAppPassword(EMAIL, PASSWORD);

        assertThrows(GmailConnectionException.class, () -> service.bind(ACCOUNT_ID, PASSWORD));
        assertFalse(service.status(ACCOUNT_ID).connected());
    }

    @Test
    void anOlderRejectedFetchCannotDeleteANewerBindingForTheSamePassword() {
        setEmail(EMAIL);
        CurrentUser.set("alice");
        service.bind(ACCOUNT_ID, PASSWORD);
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3))
                .thenAnswer(invocation -> {
                    service.bind(ACCOUNT_ID, PASSWORD);
                    throw new GmailReaderService.AppPasswordRejectedException();
                });

        assertThrows(GmailConnectionException.class, () -> service.fetch(ACCOUNT_ID, "inbox", 3));
        assertTrue(startService().status(ACCOUNT_ID).connected());
    }

    @Test
    void aFetchCannotReturnMessagesForAConnectionDisconnectedWhileReading() {
        setEmail(EMAIL);
        CurrentUser.set("alice");
        service.bind(ACCOUNT_ID, PASSWORD);
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3))
                .thenAnswer(invocation -> {
                    service.disconnect(ACCOUNT_ID);
                    return List.of(new MailMessageDto());
                });

        assertThrows(GmailConnectionException.class, () -> service.fetch(ACCOUNT_ID, "inbox", 3));
        assertFalse(startService().status(ACCOUNT_ID).connected());
    }

    @Test
    void savedGmailNeverFallsBackToImportedPasswordEvenWhenProviderIsOmitted() {
        CurrentUser.set("alice");
        EmailAccount account = new EmailAccount();
        account.setEmailType("gmail");
        account.setEmail(EMAIL);
        account.setPassword("imported-placeholder");
        when(accounts.findById(ACCOUNT_ID)).thenReturn(Optional.of(account));
        MailFetchService mail = new MailFetchService(null, gmail, service, null, null, null, accounts);
        MailFetchRequest request = new MailFetchRequest();
        request.setAccountId(ACCOUNT_ID);

        assertThrows(GmailConnectionException.class, () -> mail.fetchByRequest(request));
        request.setProvider("gmail");
        request.setAuthMode("password");
        request.setPassword(PASSWORD);
        assertThrows(GmailConnectionException.class, () -> mail.fetchByRequest(request));
        verifyNoInteractions(gmail);
    }

    @Test
    void manualFetchSavesOnlyMetadataAndReusesTheAccountOnRetry() {
        CurrentUser.set("alice");
        setEmail(EMAIL);
        when(accounts.findGmailMetadataByEmail(EMAIL)).thenReturn(List.of(), List.of(), List.of(metadata(" Alice@EXAMPLE.COM ")));
        when(accounts.save(any(EmailAccount.class))).thenAnswer(invocation -> {
            EmailAccount created = invocation.getArgument(0);
            assertEquals(EMAIL, created.getEmail());
            assertEquals("gmail", created.getEmailType());
            assertEquals("alice", created.getCreatedBy());
            assertNull(created.getPassword());
            assertNull(created.getRawData());
            created.setId(ACCOUNT_ID);
            return created;
        });
        MailMessageDto message = new MailMessageDto();
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3)).thenReturn(List.of(message));
        MailFetchService mail = new MailFetchService(null, gmail, service, null, null, null, accounts);
        MailFetchRequest request = new MailFetchRequest();
        request.setProvider("gmail");
        request.setAuthMode("password");
        request.setEmail(" Alice@EXAMPLE.COM ");
        request.setPassword("abcd efgh ijkl mnop");
        request.setFolder("inbox");
        request.setLimit(3);
        request.setSaveGmailAccount(true);

        assertEquals(List.of(message), mail.fetchByRequest(request));
        assertEquals(List.of(message), mail.fetchByRequest(request));
        verify(accounts, times(1)).save(any(EmailAccount.class));
        verify(gmail, times(2)).fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3);
        verify(gmail, never()).verifyAppPassword(EMAIL, PASSWORD);

        assertEquals(List.of(message), startService().fetch(ACCOUNT_ID, "inbox", 3));
        CurrentUser.set("bob");
        assertFalse(startService().status(ACCOUNT_ID).connected());
    }

    @Test
    void failedManualAuthenticationDoesNotCreateAnAccount() {
        CurrentUser.set("alice");
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3))
                .thenAnswer(invocation -> { throw new GmailReaderService.AppPasswordRejectedException(); });

        assertThrows(GmailReaderService.AppPasswordRejectedException.class,
                () -> service.fetchAndSave(EMAIL, PASSWORD, "inbox", 3));
        verify(accounts, never()).save(any(EmailAccount.class));
    }

    @Test
    void anInterruptedManualSaveCannotRestoreADisconnectedBinding() {
        CurrentUser.set("alice");
        setEmail(EMAIL);
        when(accounts.findGmailMetadataByEmail(EMAIL)).thenReturn(List.of(metadata(EMAIL)));
        service.bind(ACCOUNT_ID, PASSWORD);
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3)).thenAnswer(invocation -> {
            service.disconnect(ACCOUNT_ID);
            return List.of();
        });

        assertThrows(GmailConnectionException.class, () -> service.fetchAndSave(EMAIL, PASSWORD, "inbox", 3));
        assertFalse(startService().status(ACCOUNT_ID).connected());
    }

    @Test
    void anOlderManualSaveCannotOverwriteANewerExplicitBinding() {
        CurrentUser.set("alice");
        setEmail(EMAIL);
        when(accounts.findGmailMetadataByEmail(EMAIL)).thenReturn(List.of(metadata(EMAIL)));
        String newerPassword = "ponmlkjihgfedcba";
        when(gmail.fetchByAppPassword(EMAIL, PASSWORD, "inbox", 3)).thenAnswer(invocation -> {
            service.bind(ACCOUNT_ID, newerPassword);
            return List.of();
        });

        assertThrows(GmailConnectionException.class, () -> service.fetchAndSave(EMAIL, PASSWORD, "inbox", 3));
        var binding = new GmailAppPasswordStore(directory).load("alice", ACCOUNT_ID).orElseThrow();
        assertEquals(newerPassword, binding.password());
    }

    private GmailAppPasswordService startService() {
        return new GmailAppPasswordService(accounts, gmail, new GmailAppPasswordStore(directory));
    }

    private void setEmail(String email) {
        when(accounts.findGmailMetadata(ACCOUNT_ID)).thenReturn(Optional.of(metadata(email)));
    }

    private static GmailAccountMetadata metadata(String email) {
        return new GmailAccountMetadata() {
            @Override
            public Long getId() {
                return ACCOUNT_ID;
            }

            @Override
            public String getEmail() {
                return email;
            }
        };
    }
}
