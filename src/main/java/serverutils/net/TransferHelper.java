package serverutils.net;

import java.util.regex.Pattern;

import net.minecraft.entity.player.EntityPlayerMP;

public class TransferHelper {

    private static final String IPV6 = "(?=[:.]*[0-9A-Fa-f])(?=[^:]*:[^:]*:)[0-9A-Fa-f:.]{2,45}";
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._-]{1,253}|" + IPV6 + "|\\[" + IPV6 + "]");

    /** Accepts host names, IPv4 addresses and IPv6 addresses with or without brackets. */
    public static boolean isValidHost(String host) {
        return host != null && HOST.matcher(host).matches();
    }

    /** Brackets bare IPv6 addresses so that a port can't be mistaken for a part of them. */
    public static String bracketIpv6(String host) {
        return host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    public static void transfer(EntityPlayerMP player, String host, int port) {
        new MessageTransfer(host, port).sendTo(player);
    }
}
