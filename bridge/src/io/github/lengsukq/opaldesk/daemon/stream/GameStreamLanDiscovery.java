package io.github.lengsukq.opaldesk.daemon.stream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import io.github.lengsukq.opaldesk.daemon.stream.gamestream.GameStreamControlApi;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.InterfaceAddress;
import java.util.Enumeration;

/** LAN-only discovery; failure leaves explicit IP connection available. */
final class GameStreamLanDiscovery implements AutoCloseable {
    static final class Endpoint {
        final Inet4Address address;
        final int prefix;
        Endpoint(Inet4Address address,int prefix){this.address=address;this.prefix=prefix;}
    }

    static Endpoint selectEndpoint() throws Exception {
        Endpoint ethernet=null;
        Enumeration<NetworkInterface> nics=NetworkInterface.getNetworkInterfaces();
        while(nics!=null&&nics.hasMoreElements()){
            NetworkInterface nic=nics.nextElement();
            if(!nic.isUp()||nic.isLoopback()||nic.isVirtual())continue;
            String name=nic.getName();
            boolean wlan=name.startsWith("wlan")||name.startsWith("swlan");
            boolean eth=name.startsWith("eth")&&!NetworkInterfaceClassifier.isUsbTetheringInterface(name);
            if(!wlan&&!eth)continue;
            for(InterfaceAddress entry:nic.getInterfaceAddresses()){
                if(!(entry.getAddress() instanceof Inet4Address)||!entry.getAddress().isSiteLocalAddress()
                        ||entry.getNetworkPrefixLength()<8||entry.getNetworkPrefixLength()>32)continue;
                Endpoint endpoint=new Endpoint((Inet4Address)entry.getAddress(),entry.getNetworkPrefixLength());
                if(wlan)return endpoint;
                if(ethernet==null)ethernet=endpoint;
            }
        }
        return ethernet;
    }

    static boolean isLocalLanAddress(Inet4Address addr,int prefix){
        try{
            NetworkInterface nic=NetworkInterface.getByInetAddress(addr);
            if(nic==null||!nic.isUp()||nic.isLoopback()||nic.isVirtual())return false;
            String name=nic.getName();
            if(!name.startsWith("wlan")&&!name.startsWith("swlan")&&!name.startsWith("eth"))return false;
            for(InterfaceAddress entry:nic.getInterfaceAddresses())
                if(addr.equals(entry.getAddress())&&prefix==entry.getNetworkPrefixLength())return true;
        }catch(Exception ignored){}
        return false;
    }

    private final Context context;
    private final Inet4Address address;
    private NsdManager manager;
    private NsdManager.RegistrationListener listener;
    private volatile boolean registered;
    private volatile boolean closed;
    private long retryAfterMs;

    GameStreamLanDiscovery(Context context,Inet4Address address){this.context=context;this.address=address;}
    boolean isRegistered(){return registered&&!closed;}

    synchronized void start(){
        if(closed||listener!=null||android.os.SystemClock.elapsedRealtime()<retryAfterMs)return;
        retryAfterMs=android.os.SystemClock.elapsedRealtime()+15_000L;
        try{
            // Restrict discovery to the same Wi-Fi/Ethernet network as the listening socket.
            ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
            Network selected=null;
            if(cm!=null)for(Network n:cm.getAllNetworks()){
                var caps=cm.getNetworkCapabilities(n);
                var link=cm.getLinkProperties(n);
                if(caps==null||link==null||caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                        ||(!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)&&!caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)))continue;
                for(var a:link.getLinkAddresses())if(address.equals(a.getAddress()))selected=n;
                if(selected!=null)break;
            }
            if(selected==null||Build.VERSION.SDK_INT<33)return;
            manager=context.getSystemService(NsdManager.class);
            if(manager==null)return;
            NsdServiceInfo info=new NsdServiceInfo();
            info.setServiceName("OpalDesk-"+Build.MODEL);
            info.setServiceType("_nvstream._tcp.");
            info.setPort(GameStreamControlApi.HTTP_PORT);
            info.setNetwork(selected);
            listener=new NsdManager.RegistrationListener(){
                public void onServiceRegistered(NsdServiceInfo service){registered=!closed;}
                public void onRegistrationFailed(NsdServiceInfo service,int error){
                    synchronized(GameStreamLanDiscovery.this){
                        if(listener!=this)return;
                        registered=false;listener=null;
                    }
                }
                public void onServiceUnregistered(NsdServiceInfo service){registered=false;}
                public void onUnregistrationFailed(NsdServiceInfo service,int error){registered=false;}
            };
            manager.registerService(info,NsdManager.PROTOCOL_DNS_SD,listener);
        }catch(RuntimeException failure){
            registered=false;
            listener=null;
            System.err.println("OPALDESK_GAMESTREAM_NSD_UNAVAILABLE "+failure.getClass().getSimpleName());
        }
    }

    @Override public synchronized void close(){
        if(closed)return;
        closed=true;registered=false;
        if(manager!=null&&listener!=null)try{manager.unregisterService(listener);}catch(RuntimeException ignored){}
        listener=null;manager=null;
    }
}
