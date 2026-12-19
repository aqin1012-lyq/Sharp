package com.sharp.service;

import com.sharp.dto.MailMessageDto;
import jakarta.mail.Address;
import jakarta.mail.Header;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Converts Gmail MIME to a display message and extracts a contextual numeric code. */
final class GmailMessageParser {

    private static final Session MIME_SESSION = Session.getInstance(new Properties());
    private static final String CODE_LABEL = "(?<![a-z0-9])(?:(?:(?:google|account)\\s+)?"
            + "(?:verification|security|login|sign[- ]?in|authentication|confirmation)\\s+code"
            + "|one[- ]time\\s+(?:code|password|passcode|pin)|otp|passcode|(?:your|the)\\s+code)(?![a-z0-9])"
            + "|验证码|校验码|动态密码|安全代码|验证代码|認証コード";
    private static final String DIGIT_SEPARATOR = "[ \\-]";
    private static final String CODE = "(?<![a-z0-9])(?<!\\d" + DIGIT_SEPARATOR + ")(?:G-)?"
            + "(\\d{3}" + DIGIT_SEPARATOR + "\\d{3}|\\d{4}" + DIGIT_SEPARATOR + "\\d{4}|\\d{4,8})"
            + "(?![a-z0-9]|" + DIGIT_SEPARATOR + "\\d)";
    private static final Pattern CODE_AFTER_LABEL = Pattern.compile("(?:" + CODE_LABEL + ")"
            + "[\\s:：]*(?:(?:\\bis\\b|是|为)[\\s:：]*)?" + CODE, Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_BEFORE_LABEL = Pattern.compile(CODE
            + "[\\s:：]*(?:\\bis\\b\\s+)?(?:(?:your|the)\\s+)?(?:" + CODE_LABEL + ")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern LABEL_SUBJECT = Pattern.compile("(?:" + CODE_LABEL + ")[\\s:：]*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CODE_ONLY = Pattern.compile(CODE, Pattern.CASE_INSENSITIVE);

    private GmailMessageParser() { }

    static MailMessageDto parse(String raw, String folder, Instant receivedAt) {
        try {
            byte[] mime = Base64.getUrlDecoder().decode(raw);
            MimeMessage message = new MimeMessage(MIME_SESSION, new ByteArrayInputStream(mime));
            return toMessage(message, folder, receivedAt);
        } catch (IllegalArgumentException | MessagingException | IOException e) {
            throw new IllegalArgumentException("Gmail 邮件正文无法解析");
        }
    }

    static MailMessageDto toMessage(Message message, String folder, Instant receivedAt)
            throws MessagingException, IOException {
        Body body = extractBody(message);
        String htmlText = HtmlUtils.htmlUnescape(MailTextUtil.htmlToText(body.html));
        String displayText = body.text.isBlank() ? htmlText : body.text;

        MailMessageDto dto = new MailMessageDto();
        dto.setFolder(folder);
        if (receivedAt != null) {
            dto.setDate(receivedAt.toString());
        }
        dto.setSubject(message.getSubject());
        setSender(dto, message.getFrom());
        dto.setTo(MailTextUtil.joinAddresses(message.getRecipients(Message.RecipientType.TO)));
        dto.setCc(MailTextUtil.joinAddresses(message.getRecipients(Message.RecipientType.CC)));
        dto.setReplyTo(MailTextUtil.joinAddresses(message.getReplyTo()));
        dto.setForwardedTo(MailTextUtil.extractForwardedTo(headersOf(message)));
        dto.setBody(displayText);
        dto.setBodyHtml(MailTextUtil.sanitizeHtml(body.html));
        dto.setPreview(MailTextUtil.trim(displayText.replaceAll("\\s+", " ").trim(), 200));
        dto.setVerifyCode(extractCode(dto.getSubject(), body.text, htmlText));
        return dto;
    }

    static String extractCode(String subject, String text, String htmlText) {
        String normalizedSubject = normalize(subject);
        String code = matchCode(normalizedSubject);
        if (code != null) {
            return code;
        }
        boolean subjectMentionsCode = LABEL_SUBJECT.matcher(normalizedSubject).matches();
        for (String body : List.of(normalize(text), normalize(htmlText))) {
            String bodyWithoutQuotes = body.replaceAll("(?m)^[ \\t]*>.*$", "");
            code = matchCode(bodyWithoutQuotes);
            if (code != null) {
                return code;
            }
            Matcher standalone = CODE_ONLY.matcher(bodyWithoutQuotes.strip());
            if (subjectMentionsCode && standalone.matches()) {
                return normalizeCode(standalone.group(1));
            }
        }
        return null;
    }

    private static String matchCode(String text) {
        Matcher afterLabel = CODE_AFTER_LABEL.matcher(text);
        if (afterLabel.find()) {
            return normalizeCode(afterLabel.group(1));
        }
        Matcher beforeLabel = CODE_BEFORE_LABEL.matcher(text);
        return beforeLabel.find() ? normalizeCode(beforeLabel.group(1)) : null;
    }

    private static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.replace('\u00a0', ' ').replace('\u202f', ' ').replace('\u3000', ' ')
                .replace('\u2011', '-').replace('\u2013', '-');
    }

    private static String normalizeCode(String code) {
        return code.replace(" ", "").replace("-", "");
    }

    private static Body extractBody(Part part) throws MessagingException, IOException {
        String disposition = part.getDisposition();
        if (Part.ATTACHMENT.equalsIgnoreCase(disposition)
                || (!Part.INLINE.equalsIgnoreCase(disposition) && part.getFileName() != null)) {
            return Body.EMPTY;
        }
        if (part.isMimeType("text/plain")) {
            return new Body(String.valueOf(part.getContent()), null);
        }
        if (part.isMimeType("text/html")) {
            return new Body("", String.valueOf(part.getContent()));
        }
        if (!part.isMimeType("multipart/*")) {
            return Body.EMPTY;
        }
        Multipart parts = (Multipart) part.getContent();
        if (part.isMimeType("multipart/related") && parts.getCount() > 0) {
            return extractBody(relatedRoot(part, parts));
        }
        boolean alternative = part.isMimeType("multipart/alternative");
        StringBuilder text = new StringBuilder();
        String html = null;
        for (int i = 0; i < parts.getCount(); i++) {
            Body child = extractBody(parts.getBodyPart(i));
            if (!child.text.isBlank()) {
                if (alternative) {
                    text.setLength(0);
                } else if (!text.isEmpty()) {
                    text.append('\n');
                }
                text.append(child.text);
            }
            if (child.html != null && !child.html.isBlank() && (alternative || html == null)) {
                html = child.html;
            }
        }
        return new Body(text.toString(), html);
    }

    private static Part relatedRoot(Part part, Multipart parts) throws MessagingException {
        String rootId = new ContentType(part.getContentType()).getParameter("start");
        if (rootId != null) {
            for (int i = 0; i < parts.getCount(); i++) {
                Part child = parts.getBodyPart(i);
                String[] contentIds = child.getHeader("Content-ID");
                if (contentIds != null && contentIds.length > 0 && rootId.equals(contentIds[0])) {
                    return child;
                }
            }
        }
        return parts.getBodyPart(0);
    }

    private static void setSender(MailMessageDto dto, Address[] senders) {
        if (senders == null || senders.length == 0) {
            return;
        }
        if (senders[0] instanceof InternetAddress sender) {
            dto.setFrom(sender.getAddress());
            dto.setFromName(sender.getPersonal());
        } else {
            dto.setFrom(senders[0].toString());
        }
    }

    private static Map<String, List<String>> headersOf(Message message) throws MessagingException {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Enumeration<Header> all = message.getAllHeaders();
        while (all.hasMoreElements()) {
            Header header = all.nextElement();
            headers.computeIfAbsent(header.getName(), key -> new ArrayList<>()).add(header.getValue());
        }
        return headers;
    }

    private record Body(String text, String html) {
        private static final Body EMPTY = new Body("", null);
    }
}
