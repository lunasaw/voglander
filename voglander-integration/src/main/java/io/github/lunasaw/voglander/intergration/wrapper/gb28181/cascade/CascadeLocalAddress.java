package io.github.lunasaw.voglander.intergration.wrapper.gb28181.cascade;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.function.Function;

import org.apache.commons.lang3.StringUtils;

/** 选择级联信令对外通告地址，与监听套接字的绑定地址分开。 */
public final class CascadeLocalAddress {

    private CascadeLocalAddress() {
    }

    public static String resolve(String localIp, String clientDomain, String peer) {
        return resolve(localIp, clientDomain, peer, CascadeLocalAddress::routeAddress);
    }

    static String resolve(String localIp, String clientDomain, String peer, Function<String, String> route) {
        if (StringUtils.isBlank(peer)) return StringUtils.defaultIfBlank(localIp, clientDomain);
        boolean localPeer = loopback(peer);
        if (usable(localIp, localPeer)) return localIp;
        if (localPeer) return "127.0.0.1";
        if (usable(clientDomain, false)) return clientDomain;
        String address = route.apply(peer);
        if (!usable(address, false)) {
            throw new IllegalArgumentException("无法确定级联出口地址，请配置本端 SIP 地址");
        }
        return address;
    }

    private static boolean usable(String address, boolean localPeer) {
        return StringUtils.isNotBlank(address) && !"0.0.0.0".equals(address) && !"::".equals(address)
            && !"0:0:0:0:0:0:0:0".equals(address) && (localPeer || !loopback(address));
    }

    private static boolean loopback(String address) {
        return "localhost".equalsIgnoreCase(address) || address.startsWith("127.")
            || "::1".equals(address) || "0:0:0:0:0:0:0:1".equals(address);
    }

    private static String routeAddress(String peer) {
        // UDP connect 只查询内核选路，不发送数据报，也不探测上级服务。
        try (DatagramSocket socket = new DatagramSocket(null)) {
            socket.connect(new InetSocketAddress(InetAddress.getByName(peer), 5060));
            return socket.getLocalAddress().getHostAddress();
        } catch (IOException e) {
            throw new IllegalArgumentException("无法确定级联出口地址，请配置本端 SIP 地址", e);
        }
    }
}
