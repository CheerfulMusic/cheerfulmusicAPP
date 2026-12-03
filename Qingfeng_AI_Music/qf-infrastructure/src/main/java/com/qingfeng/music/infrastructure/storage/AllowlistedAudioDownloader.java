package com.qingfeng.music.infrastructure.storage;

import com.qingfeng.music.generation.application.port.AudioDownloader;
import java.io.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/** Every connection, including redirects and resumed reads, checks the recorded supplier URL. */
public final class AllowlistedAudioDownloader implements AudioDownloader {
    @FunctionalInterface public interface RecordedSources { boolean matches(String task,String candidate,String url); }
    private static final long MAX_BYTES = 20L * 1024 * 1024;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d{1,10})-(\\d{1,10})/(\\d{1,10})");
    private final Set<String> hosts;
    private final ProviderAudioUrls providerUrls;
    private final int rangeBytes;
    private RecordedSources recordedSources = (task,candidate,url) -> false;

    public AllowlistedAudioDownloader(Set<String> hosts) { this(hosts,new ProviderAudioUrls()); }
    public AllowlistedAudioDownloader(Set<String> hosts, ProviderAudioUrls providerUrls) { this(hosts,providerUrls,0); }
    public AllowlistedAudioDownloader(Set<String> hosts, ProviderAudioUrls providerUrls, int rangeBytes) {
        if (rangeBytes != 0 && (rangeBytes < 32768 || rangeBytes > 1048576))
            throw new IllegalArgumentException("Audio range bytes must be zero or between 32 KiB and 1 MiB");
        this.hosts = Set.copyOf(hosts);
        this.providerUrls = providerUrls;
        this.rangeBytes = rangeBytes;
    }
    public AllowlistedAudioDownloader withRecordedSources(RecordedSources sources) {
        recordedSources = Objects.requireNonNull(sources);
        return this;
    }
    @Override public void restoreApproval(String task,String candidate,String url) throws IOException {
        URI uri = parse(url);
        if (uri.getHost() == null) throw new DownloadFailure(Problem.INVALID_URL);
        if (hosts.contains(uri.getHost().toLowerCase(Locale.ROOT)) || providerUrls.contains(uri)) return;
        if (recordedSources.matches(task,candidate,url)) providerUrls.approve(url);
    }
    private static URI parse(String url) throws IOException {
        try { return URI.create(url); }
        catch (RuntimeException invalid) { throw new DownloadFailure(Problem.INVALID_URL); }
    }
    @Override public InputStream open(String url) throws IOException {
        return open(url, false);
    }
    @Override public InputStream openForRetry(String url) throws IOException {
        return open(url, rangeBytes > 0);
    }
    private InputStream open(String url, boolean useRanges) throws IOException {
        URI uri = parse(url);
        long deadline = System.nanoTime() + Duration.ofSeconds(useRanges ? 240 : 40).toNanos();
        try {
            HttpURLConnection response = connect(uri, !useRanges ? null : "bytes=0-" + (rangeBytes - 1), null, deadline);
            int status = response.getResponseCode();
            if (status == 200) return whole(response,deadline);
            try {
                if (useRanges && status == 206) {
                    String etag = response.getHeaderField("ETag");
                    if (strongTag(etag)) return new RangeStream(response,etag,deadline);
                } else if (!useRanges || status != 416) {
                    throw statusFailure(status);
                }
            } finally { response.disconnect(); }
            HttpURLConnection full = connect(uri,null,null,deadline);
            return whole(full,deadline);
        } catch (DownloadFailure failure) { throw failure; }
        catch (SocketTimeoutException failure) { throw new DownloadFailure(Problem.CONNECT_TIMEOUT,failure); }
        catch (IOException failure) { throw new DownloadFailure(Problem.IO,failure); }
    }
    private static boolean strongTag(String value) {
        if (value == null || value.length() < 2 || value.length() > 512 || value.charAt(0) != '"' || value.charAt(value.length()-1) != '"') return false;
        for (int i=1;i<value.length()-1;i++) {
            char c=value.charAt(i);
            if (c < 0x21 || c == '"' || c == 0x7f) return false;
        }
        return true;
    }
    private static int remaining(long deadline,int maxMillis) throws DownloadFailure {
        long nanos=deadline-System.nanoTime();
        if (nanos<=0) throw new DownloadFailure(Problem.DEADLINE);
        return (int)Math.min(maxMillis,1+(nanos-1)/1_000_000);
    }
    private HttpURLConnection connect(URI uri,String range,String etag,long deadline) throws IOException {
        for (int redirects=0;redirects<=3;redirects++) {
            validate(uri);
            var connection=(HttpURLConnection)uri.toURL().openConnection();
            connection.setConnectTimeout(remaining(deadline,5000));
            connection.setReadTimeout(remaining(deadline,30000));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept-Encoding","identity");
            if (range!=null) connection.setRequestProperty("Range",range);
            if (etag!=null) connection.setRequestProperty("If-Match",etag);
            try {
                int status=connection.getResponseCode();
                if (status<300 || status>=400) return connection;
                String location=connection.getHeaderField("Location");
                if (location==null) throw new DownloadFailure(Problem.INVALID_URL);
                try {
                    URI target=uri.resolve(location);
                    // The authenticated ACE result authorizes its first signed CDN redirect only.
                    if (ProviderAudioUrls.isAceDownload(uri) && providerUrls.contains(uri)) providerUrls.approve(target.toString());
                    uri=target;
                }
                catch(IllegalArgumentException invalid) { throw new DownloadFailure(Problem.INVALID_URL); }
            } catch(IOException|RuntimeException failure) { connection.disconnect(); throw failure; }
            connection.disconnect();
        }
        throw new DownloadFailure(Problem.INVALID_URL);
    }
    private static DownloadFailure statusFailure(int status) {
        if (status==401 || status==403 || status==404 || status==410) return new DownloadFailure(Problem.LINK_EXPIRED);
        return new DownloadFailure(status==412 ? Problem.INCOMPLETE_BODY : Problem.HTTP_STATUS);
    }
    private static InputStream whole(HttpURLConnection connection,long deadline) throws IOException {
        try {
            if (connection.getResponseCode()!=200) throw statusFailure(connection.getResponseCode());
            long expected=connection.getContentLengthLong();
            if (expected>MAX_BYTES) throw new DownloadFailure(Problem.SIZE_LIMIT);
            return new FilterInputStream(connection.getInputStream()) {
                long received;
                @Override public int read() throws IOException {
                    byte[] one=new byte[1];
                    return read(one,0,1)<0 ? -1 : Byte.toUnsignedInt(one[0]);
                }
                @Override public int read(byte[] buffer,int offset,int length) throws IOException {
                    if (length==0) return 0;
                    remaining(deadline,30000);
                    int count;
                    try { count=super.read(buffer,offset,length); }
                    catch(SocketTimeoutException failure) { throw new DownloadFailure(Problem.READ_TIMEOUT,failure); }
                    catch(IOException failure) { throw new DownloadFailure(Problem.IO,failure); }
                    remaining(deadline,30000);
                    if (count<0 && expected>=0 && received!=expected) throw new DownloadFailure(Problem.INCOMPLETE_BODY);
                    if (count>0 && (received+=count)>MAX_BYTES) throw new DownloadFailure(Problem.SIZE_LIMIT);
                    return count;
                }
                @Override public void close() throws IOException { try { super.close(); } finally { connection.disconnect(); } }
            };
        } catch(IOException|RuntimeException failure) { connection.disconnect(); throw failure; }
    }
    private final class RangeStream extends InputStream {
        private final URI source;
        private final String etag;
        private final long deadline;
        private long total=-1, next;
        private ByteArrayInputStream chunk;
        private boolean closed;

        RangeStream(HttpURLConnection first,String etag,long deadline) throws IOException {
            this.source=parse(first.getURL().toExternalForm());
            this.etag=etag;
            this.deadline=deadline;
            receive(first);
        }
        private void receive(HttpURLConnection response) throws IOException {
            int status=response.getResponseCode();
            if (status!=206) throw statusFailure(status);
            String encoding=response.getHeaderField("Content-Encoding");
            var range=CONTENT_RANGE.matcher(Objects.toString(response.getHeaderField("Content-Range"),""));
            if (!range.matches() || !etag.equals(response.getHeaderField("ETag")) ||
                    !source.equals(parse(response.getURL().toExternalForm())) ||
                    (encoding!=null && !encoding.equalsIgnoreCase("identity")))
                throw new DownloadFailure(Problem.INCOMPLETE_BODY);
            long start=Long.parseLong(range.group(1)), end=Long.parseLong(range.group(2)), size=Long.parseLong(range.group(3));
            if (size>MAX_BYTES) throw new DownloadFailure(Problem.SIZE_LIMIT);
            if (size<=next || start!=next || end!=Math.min(next+rangeBytes,size)-1 || (total!=-1 && total!=size))
                throw new DownloadFailure(Problem.INCOMPLETE_BODY);
            int length=(int)(end-start+1);
            long declared=response.getContentLengthLong();
            if (declared>=0 && declared!=length) throw new DownloadFailure(Problem.INCOMPLETE_BODY);
            byte[] bytes=new byte[length];
            try (var input=response.getInputStream()) {
                int offset=0;
                while (offset<length) {
                    remaining(deadline,30000);
                    int count=input.read(bytes,offset,length-offset);
                    if (count<0) throw new DownloadFailure(Problem.INCOMPLETE_BODY);
                    offset+=count;
                }
                remaining(deadline,30000);
                if (input.read()!=-1) throw new DownloadFailure(Problem.INCOMPLETE_BODY);
            }
            remaining(deadline,30000);
            total=size;
            next=end+1;
            chunk=new ByteArrayInputStream(bytes);
        }
        private void refill() throws IOException {
            String range="bytes="+next+"-"+(Math.min(total,next+rangeBytes)-1);
            for (int attempt=0; ;attempt++) {
                HttpURLConnection connection=null;
                try {
                    connection=connect(source,range,etag,deadline);
                    receive(connection);
                    return;
                } catch (DownloadFailure failure) { throw failure; }
                catch (IOException failure) {
                    if (attempt>=1) throw new DownloadFailure(Problem.IO,failure);
                } finally { if (connection!=null) connection.disconnect(); }
            }
        }
        @Override public int read() throws IOException {
            byte[] one=new byte[1];
            return read(one,0,1)<0 ? -1 : Byte.toUnsignedInt(one[0]);
        }
        @Override public int read(byte[] buffer,int offset,int length) throws IOException {
            Objects.checkFromIndexSize(offset,length,buffer.length);
            if (closed) throw new IOException("Audio stream closed");
            if (length==0) return 0;
            if (chunk.available()==0) {
                if (next==total) return -1;
                refill();
            }
            return chunk.read(buffer,offset,length);
        }
        @Override public void close() { closed=true; chunk=null; }
    }
    public void validate(URI uri)throws IOException {
        if(!"https".equalsIgnoreCase(uri.getScheme())||uri.getHost()==null
            ||uri.getUserInfo()!=null||uri.getFragment()!=null||(uri.getPort()!=-1&&uri.getPort()!=443))throw new DownloadFailure(Problem.INVALID_URL);
        if(!hosts.contains(uri.getHost().toLowerCase(Locale.ROOT))&&!providerUrls.contains(uri))throw new DownloadFailure(Problem.URL_NOT_REGISTERED);
        for(var address:InetAddress.getAllByName(uri.getHost())){
            byte[] bytes=address.getAddress();
            if(address.isAnyLocalAddress()||address.isLoopbackAddress()||address.isLinkLocalAddress()||address.isSiteLocalAddress()||address.isMulticastAddress()
                ||(bytes.length==16&&(bytes[0]&0xfe)==0xfc)||(bytes.length==4&&(bytes[0]&255)==100&&(bytes[1]&255)>=64&&(bytes[1]&255)<=127))throw new IOException("不允许访问内部音频地址");
        }
    }
}
