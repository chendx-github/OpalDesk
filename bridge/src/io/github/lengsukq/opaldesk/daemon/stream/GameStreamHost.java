package io.github.lengsukq.opaldesk.daemon.stream;

import io.github.lengsukq.opaldesk.daemon.DaemonConfig;
import io.github.lengsukq.opaldesk.daemon.ipc.BridgeProtocol;
import io.github.lengsukq.opaldesk.daemon.platform.AndroidServices;
import io.github.lengsukq.opaldesk.daemon.security.SelfSignedCertGenerator;
import io.github.lengsukq.opaldesk.daemon.stream.gamestream.*;
import io.github.lengsukq.opaldesk.daemon.util.DaemonStorage;
import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.security.SecureRandom;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Explicitly enabled, private-LAN-only GameStream host. No listener when disabled. */
final class GameStreamHost implements GameStreamControlApi.DesktopBackend, AutoCloseable {
    private final AndroidServices services;
    private final DaemonConfig config;
    private final Supplier<GameStreamDesktopResources> reserve;
    private final Supplier<Collection<Integer>> uids;
    private final Runnable changed;
    private final AtomicReference<GameStreamDesktopSession> active=new AtomicReference<>();
    private final LinkedHashSet<String> usedKeys=new LinkedHashSet<>();
    private GameStreamControlServer server;
    private GameStreamPairingCoordinator pairing;
    private GameStreamTrustStore trust;
    private GameStreamLanDiscovery discovery;
    private java.util.concurrent.ScheduledExecutorService networkWatch;
    private Inet4Address bind;
    private volatile GameStreamEncoderCapabilities capabilities;
    private boolean permanentlyClosed;
    private boolean disabling;
    private volatile boolean enabled;

    GameStreamHost(AndroidServices services, DaemonConfig config,
            Supplier<GameStreamDesktopResources> reserve,Supplier<Collection<Integer>> uids,Runnable changed){
        this.services=services;this.config=config;this.reserve=reserve;this.uids=uids;this.changed=changed;
    }

    synchronized boolean enable(Inet4Address address,int prefix) throws Exception {
        if(permanentlyClosed||disabling||!address.isSiteLocalAddress())return false;
        if(enabled)return address.equals(bind);
        if(active.get()!=null||!GameStreamNativeLibrary.load())return false;
        capabilities=GameStreamEncoderCapabilities.detect();
        if(!capabilities.available())return false;
        var identity=SelfSignedCertGenerator.loadOrCreateGameStreamIdentity(
                new File(DaemonStorage.CONFIG,"gamestream_identity.p12"),"OpalDesk","OpalDeskGameStreamLocal".toCharArray());
        var pins=new GameStreamTrustStore(new File(DaemonStorage.CONFIG,"gamestream_pins"));
        var approval=new GameStreamPairingCoordinator(identity,pins,new SecureRandom(),()->System.nanoTime()/1_000_000L);
        GameStreamControlServer candidate=null;
        try{
            candidate=new GameStreamControlServer(address,prefix,GameStreamControlApi.HTTP_PORT,
                    GameStreamControlApi.HTTPS_PORT,identity,pins,approval,"OpalDesk",this);
            bind=address;trust=pins;pairing=approval;server=candidate;enabled=true;
            candidate.start();
            discovery=new GameStreamLanDiscovery(services.context,address);
            discovery.start();
            networkWatch=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{
                Thread t=new Thread(r,"OpalGameStreamLanWatch");t.setDaemon(true);return t;
            });
            networkWatch.scheduleWithFixedDelay(()->{
                if(enabled&&!GameStreamLanDiscovery.isLocalLanAddress(address,prefix)) {disable();return;}
                synchronized(this){if(enabled&&discovery!=null)discovery.start();}
            },2,2,java.util.concurrent.TimeUnit.SECONDS);
            return true;
        }catch(Exception failure){
            enabled=false;server=null;pairing=null;trust=null;bind=null;
            if(discovery!=null){discovery.close();discovery=null;}
            if(networkWatch!=null){networkWatch.shutdownNow();networkWatch=null;}
            if(candidate!=null)candidate.close();else approval.close();
            throw failure;
        }
    }

    boolean isEnabled(){return enabled;}
    boolean isPlaying(){var session=active.get();return session!=null&&session.isPlaying();}
    org.json.JSONObject stats() throws org.json.JSONException {
        var session=active.get();return session==null?new org.json.JSONObject():session.stats();
    }
    synchronized String bindAddress(){return bind==null?"":bind.getHostAddress();}
    synchronized boolean discovered(){return discovery!=null&&discovery.isRegistered();}
    @Override public boolean active(){return active.get()!=null;}
    @Override public int codecSupport(){var c=capabilities;return c==null?1:c.codecSupport();}
    @Override public int hevcPixels(){var c=capabilities;return c==null?0:c.hevcPixels();}
    GameStreamStreamConfig.Limits limits(){var c=capabilities;return c==null?GameStreamStreamConfig.Limits.p0():c.limits();}
    GameStreamDesktopResources.Geometry geometry(){var session=active.get();return session==null?null:session.geometry();}
    int displayId(){var g=geometry();return g==null?-1:g.displayId;}
    void syncAudioUids(){var session=active.get();if(session!=null)session.syncAudioUids();}
    synchronized GameStreamPairingCoordinator.Request pending(){return pairing==null?null:pairing.pendingRequest();}
    synchronized boolean approve(String requestId,String pin)throws Exception{
        return enabled&&pairing!=null&&pairing.approve(requestId,pin);
    }
    synchronized boolean reject(String requestId){return pairing!=null&&pairing.reject(requestId);}
    synchronized java.util.Set<String> pins(){return trust==null?java.util.Collections.emptySet():trust.listPins();}

    @Override public synchronized String launch(String peer,String fingerprint,byte[] key,int keyId)throws Exception{
        if(!enabled||active.get()!=null||trust==null||!trust.listPins().contains(fingerprint))return null;
        InetAddress ip=InetAddress.getByName(peer);
        if(!(ip instanceof Inet4Address)||!ip.isSiteLocalAddress())return null;
        // Refuse nonce reuse for the lifetime of this daemon, including canceled launches.
        String digest=SelfSignedCertGenerator.sha256Hex(key);
        if(usedKeys.contains(digest)||usedKeys.size()>=4096)return null;
        var desktop=reserve.get();
        if(desktop==null)return null;
        usedKeys.add(digest);
        var session=new GameStreamDesktopSession(fingerprint,desktop,services.context,bind,(Inet4Address)ip,
                key,keyId,config.getCastAudioBitrate(),config.getAudioRouteMode()==BridgeProtocol.AUDIO_ROUTE_SPLIT_BY_APP,
                uids,capabilities,this::ended);
        active.set(session);
        try{
            String url=session.open();
            changed.run();
            return url;
        }catch(Exception|LinkageError failure){
            session.close();
            return null;
        }
    }

    private void ended(GameStreamDesktopSession session){
        if(active.compareAndSet(session,null))changed.run();
    }
    @Override public String resume(String peer,String fingerprint,byte[] key,int keyId)throws Exception{
        var old=active.get();
        if(old!=null){
            if(!old.fingerprint.equals(fingerprint))return null;
            // Reject a replay before disrupting the current desktop.
            synchronized(this){
                if(!enabled||trust==null||!trust.listPins().contains(fingerprint)
                        ||usedKeys.contains(SelfSignedCertGenerator.sha256Hex(key)))return null;
            }
            old.close();
            if(!old.awaitDrained(3000))return null;
        }
        // Re-negotiate a fresh transport and key. Desktop preservation requires a separate
        // display/transport lifetime and is deliberately not claimed by this fallback.
        return launch(peer,fingerprint,key,keyId);
    }
    @Override public boolean cancel(String fingerprint){
        var session=active.get();
        if(session==null)return true;
        if(!session.fingerprint.equals(fingerprint))return false;
        session.close();return session.awaitDrained(3000);
    }
    boolean disconnect(){var session=active.get();if(session==null)return true;session.close();return session.awaitDrained(3000);}
    boolean revoke(String fingerprint)throws Exception{
        synchronized(this){if(trust==null||!trust.revoke(fingerprint))return false;}
        cancel(fingerprint);return true;
    }
    void disable(){
        GameStreamControlServer old;
        GameStreamLanDiscovery oldDiscovery;
        java.util.concurrent.ScheduledExecutorService oldWatch;
        synchronized(this){
            if(disabling)return;
            disabling=true;
            enabled=false;old=server;server=null;pairing=null;trust=null;bind=null;
            oldDiscovery=discovery;discovery=null;oldWatch=networkWatch;networkWatch=null;
        }
        try{
            if(oldWatch!=null)oldWatch.shutdown();
            if(oldDiscovery!=null)oldDiscovery.close();
            if(old!=null)old.close();
            disconnect();
        }finally{
            synchronized(this){disabling=false;}
            changed.run();
        }
    }
    @Override public void close(){
        synchronized(this){permanentlyClosed=true;}
        disable();
    }
}
