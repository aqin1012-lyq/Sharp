package com.sharp.service;

import com.sharp.dto.MailMessageDto;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Base64;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class GmailMessageParserTest {

    @Test
    void identifiesNumericCodesWithContextAndPreservesLeadingZeros() {
        assertEquals("482916", GmailMessageParser.extractCode("邮件", "验证码482916", ""));
        assertEquals("012345", GmailMessageParser.extractCode("账户登录", "您的验证码是 012345。", ""));
        assertEquals("012345", GmailMessageParser.extractCode("Login", "Your verification code is 012 345", ""));
        assertEquals("12345678", GmailMessageParser.extractCode("验证码：1234-5678", "", ""));
        assertEquals("384920", GmailMessageParser.extractCode("G-384920 is your Google verification code.", "", ""));
        assertEquals("482916", GmailMessageParser.extractCode("Verification code", "482916", ""));
    }

    @Test
    void rejectsUnrelatedNumbersAndSubstrings() {
        assertNull(GmailMessageParser.extractCode("Invoice 729415", "Welcome to 2026", ""));
        assertNull(GmailMessageParser.extractCode("Login", "Your verification code expires in 2026", ""));
        assertNull(GmailMessageParser.extractCode("Login", "Security code: 1234567890", ""));
        assertNull(GmailMessageParser.extractCode("Login", "验证码：2026-12-06", ""));
        assertNull(GmailMessageParser.extractCode("Login", "> Your verification code is 123456", ""));
        assertEquals("482916", GmailMessageParser.extractCode("Postcode 90210", "Your code is 482916", ""));
    }

    @Test
    void checksHtmlAlternativeAndDisregardsAttachedText() throws Exception {
        MimeMessage message = new MimeMessage(Session.getInstance(new Properties()));
        message.setSubject("账户确认", "UTF-8");
        message.addHeader("Delivered-To", "example@example.test");
        MimeBodyPart plain = new MimeBodyPart();
        plain.setText("View the HTML message", "UTF-8");
        MimeBodyPart html = new MimeBodyPart();
        html.setContent("<div>验证码：<b>&#48;&#49;&#50;&nbsp;345</b></div>", "text/html; charset=UTF-8");
        MimeMultipart alternative = new MimeMultipart("alternative");
        alternative.addBodyPart(plain);
        alternative.addBodyPart(html);
        MimeBodyPart body = new MimeBodyPart();
        body.setContent(alternative);
        MimeBodyPart attachment = new MimeBodyPart();
        attachment.setText("Verification code: 987654", "UTF-8");
        attachment.setFileName("attachment.txt");
        attachment.setDisposition(Part.ATTACHMENT);
        MimeMultipart mixed = new MimeMultipart("mixed");
        mixed.addBodyPart(body);
        mixed.addBodyPart(attachment);
        message.setContent(mixed);
        message.saveChanges();

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        message.writeTo(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.toByteArray());
        MailMessageDto result = GmailMessageParser.parse(raw, "收件箱", Instant.EPOCH);

        assertEquals("账户确认", result.getSubject());
        assertEquals("example@example.test", result.getForwardedTo());
        assertEquals("View the HTML message", result.getBody().strip());
        assertTrue(result.getBodyHtml().contains("验证码"));
        assertEquals("012345", result.getVerifyCode());
    }
}
