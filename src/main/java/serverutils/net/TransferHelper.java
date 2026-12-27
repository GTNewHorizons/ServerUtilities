package serverutils.net;

import java.util.regex.Pattern;

import net.minecraft.entity.player.EntityPlayerMP;

import com.google.common.net.InetAddresses;

public class TransferHelper {

    private static final Pattern NAME = Pattern.compile("([A-Za-z0-9_-]{1,63}\\.)*[A-Za-z0-9_-]{1,63}\\.?");
    private static final Pattern IP = Pattern.compile("[0-9.]+|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    /** Accepts host names, IPv4 addresses and IPv6 addresses with or without brackets. */
    public static boolean isValidHost(String host) {
        if (host == null || host.length() > 254) return false;
        String ip = host.matches("\\[.*:.*]") ? host.substring(1, host.length() - 1) : host;
        if (IP.matcher(ip).matches()) return !ip.equals("::") && InetAddresses.isInetAddress(ip);
        return NAME.matcher(host).matches();
    }

    /** Brackets bare IPv6 addresses so that a port can't be mistaken for a part of them. */
    public static String bracketIpv6(String host) {
        return host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    public static void transfer(EntityPlayerMP player, String host, int port) {
        new MessageTransfer(host, port).sendTo(player);
    }
}
