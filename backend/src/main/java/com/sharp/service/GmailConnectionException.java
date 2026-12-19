package com.sharp.service;

/** Google 授权连接已失效，需要重新授权。 */
public class GmailConnectionException extends RuntimeException {
    public GmailConnectionException(String message) {
        super(message);
    }
}
