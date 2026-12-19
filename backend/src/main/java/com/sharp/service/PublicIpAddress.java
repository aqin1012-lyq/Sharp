package com.sharp.service;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

final class PublicIpAddress {

    private PublicIpAddress() {
    }

    static InetAddress parseLiteral(String value) {
        try {
            if (value.matches("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")) {
                String[] parts = value.split("\\.");
                byte[] bytes = new byte[4];
                for (int index = 0; index < bytes.length; index++) {
                    int number = Integer.parseInt(parts[index]);
                    if (number > 255) return null;
                    bytes[index] = (byte) number;
                }
                return InetAddress.getByAddress(bytes);
            }
            if (value.indexOf(':') >= 0 && value.matches("[0-9A-Fa-f:.]+")) {
                InetAddress address = InetAddress.getByName(value);
                return address instanceof Inet4Address ? null : address;
            }
        } catch (UnknownHostException ignored) {
            // This method accepts IP literals only.
        }
        return null;
    }

    static boolean isPublic(InetAddress address) {
        byte[] bytes = address.getAddress();
        int first = Byte.toUnsignedInt(bytes[0]);
        int second = Byte.toUnsignedInt(bytes[1]);
        int third = Byte.toUnsignedInt(bytes[2]);
        int fourth = Byte.toUnsignedInt(bytes[3]);

        if (address instanceof Inet4Address) {
            // Exclude IANA special-purpose ranges and the Azure platform service IP.
            return !(first == 0 || first == 10 || first == 127 || first >= 224
                    || (first == 100 && second >= 64 && second <= 127)
                    || (first == 169 && second == 254)
                    || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && (second == 168 || (second == 0 && (third == 0 || third == 2))))
                    || (first == 192 && ((second == 31 && third == 196) || (second == 52 && third == 193)
                            || (second == 88 && third == 99) || (second == 175 && third == 48)))
                    || (first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100)))
                    || (first == 203 && second == 0 && third == 113)
                    || (first == 168 && second == 63 && third == 129 && fourth == 16));
        }

        // Allow global unicast addresses and exclude translation and documentation ranges.
        return (first & 0xe0) == 0x20
                && !(first == 0x20 && second == 0x01 && (third <= 1 || (third == 0x0d && fourth == 0xb8)))
                && !(first == 0x20 && second == 0x02)
                && !(first == 0x3f && second == 0xff && third <= 0x0f)
                && !(first == 0x26 && second == 0x20 && third == 0 && fourth == 0x4f
                        && bytes[4] == (byte) 0x80 && bytes[5] == 0);
    }
}
