package com.mydeepdesign.phub;

import android.media.*;
import com.k2fsa.sherpa.onnx.*;
import java.nio.*;
import java.io.*;
import org.json.*;

// Decode only this window. Downmix interleaved PCM16 and resample to SenseVoice input.
final class VideoAsr {
    // Silero can leave uninterrupted speech in one long segment. Use the quietest
    // 80 ms window near the boundary, then decode each slice at its own sample time.
    static int sliceEnd(float[] samples, int from) {
        final int rate=16000;
        if(samples.length-from<=5*rate)return samples.length;
        int best=from+4*rate;
        double lowest=Double.POSITIVE_INFINITY;
        int last=Math.min(from+5*rate,samples.length-rate);
        for(int at=from+2*rate;at<=last;at+=160){
            double energy=0;
            for(int i=at-640;i<at+640;i++)energy+=samples[i]*samples[i];
            if(energy<=lowest){lowest=energy;best=at;}
        }
        return best;
    }

    static JSONArray transcribe(File dir, File video, int offset, int duration, Runnable guard) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        OfflineRecognizer recognizer = null;
        Vad vad = null;
        try {
            ex.setDataSource(video.getPath());
            int i=0;
            while(i<ex.getTrackCount() && !ex.getTrackFormat(i).getString("mime").startsWith("audio/")) i++;
            if(i==ex.getTrackCount())return new JSONArray();
            ex.selectTrack(i);
            ex.seekTo(offset*1000L,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            MediaFormat f=ex.getTrackFormat(i);
            int rate=f.getInteger("sample-rate"), channels=f.getInteger("channel-count");
            long phase=0;
            double sum=0;
            int count=0;
            codec=MediaCodec.createDecoderByType(f.getString("mime"));
            codec.configure(f,null,null,0);
            codec.start();
            ByteBuffer audio=dir.getName().startsWith("phub-asr-")
                ? ByteBuffer.allocate(duration*32).order(ByteOrder.LITTLE_ENDIAN) : null;
            if(audio==null){
            OfflineRecognizerConfig cfg=new OfflineRecognizerConfig();
            OfflineModelConfig model=cfg.getModelConfig();
            model.setTokens(new File(dir,"tokens.txt").getPath());
            model.setNumThreads(3);
            model.getSenseVoice().setModel(new File(dir,"model.int8.onnx").getPath());
            model.getSenseVoice().setLanguage("auto");
            recognizer=new OfflineRecognizer(null,cfg);
            VadModelConfig vc=new VadModelConfig();
            SileroVadModelConfig sv=vc.getSileroVadModelConfig();
            sv.setModel(new File(dir,"vad.onnx").getPath());
            sv.setMinSilenceDuration(0.19f);
            sv.setMinSpeechDuration(0.20f);
            sv.setMaxSpeechDuration(5f);
            sv.setThreshold(0.53f);
            vad=new Vad(null,vc);
            }
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            boolean eos=false,done=false;
            float[] window=new float[512];
            int used=0,origin=Integer.MIN_VALUE;
            JSONArray lines=new JSONArray();
            while(!done){
                guard.run();
                if(!eos){
                    int j=codec.dequeueInputBuffer(10000);
                    if(j>=0){
                        int n=ex.readSampleData(codec.getInputBuffer(j),0);
                        eos=n<0 || ex.getSampleTime()>=(offset+duration)*1000L;
                        codec.queueInputBuffer(j,0,eos?0:n,eos?0:ex.getSampleTime(),eos?4:0);
                        if(!eos) ex.advance();
                    }
                }
                int k=codec.dequeueOutputBuffer(info,10000);
                if(k==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){
                    MediaFormat output=codec.getOutputFormat();
                    rate=output.getInteger("sample-rate");
                    channels=output.getInteger("channel-count");
                    if(rate<8000 || channels<1 || (output.containsKey("pcm-encoding") &&
                        output.getInteger("pcm-encoding")!=AudioFormat.ENCODING_PCM_16BIT))
                        throw new IOException("不支持的音频格式");
                }
                if(k<0)continue;
                done=(info.flags&4)!=0;
                if(info.size>0){
                    long pts=info.presentationTimeUs-offset*1000L;
                    ByteBuffer pcm=codec.getOutputBuffer(k).order(ByteOrder.LITTLE_ENDIAN);
                    int frame=0;
                    while(pcm.remaining()>=2*channels){
                        long at=pts+1000000L*frame++/rate;
                        int mix=0;
                        for(int ch=0;ch<channels;ch++)mix+=pcm.getShort();
                        if(at<0 || at>=duration*1000L)continue;
                        if(origin==Integer.MIN_VALUE)origin=(int)(at/1000);
                        sum+=mix/(32768.0*channels);count++;
                        phase+=16000;
                        if(phase<rate)continue;
                        float sample=(float)(sum/count);
                        sum=0;count=0;
                        while(phase>=rate){
                            phase-=rate;
                            if(audio!=null){
                                if(audio.remaining()>=2)audio.putShort((short)(sample*32768));
                                continue;
                            }
                            window[used++]=sample;
                        if(used==512){vad.acceptWaveform(window);used=0;}
                        }
                    }
                }
                codec.releaseOutputBuffer(k,false);
                if(audio!=null)continue;
                if(done){
                    if(used>0){java.util.Arrays.fill(window,used,512,0);vad.acceptWaveform(window);}
                    vad.flush();
                }
                while(!vad.empty()){
                    SpeechSegment seg=vad.front();
                    float[] samples=seg.getSamples();
                    long base=seg.getStart();
                    vad.pop();
                    for(int from=0;from<samples.length;){
                        guard.run();
                        int to=sliceEnd(samples,from);
                        int start=Math.max(0,origin+(int)((base+from)/16));
                        int end=Math.min(duration,origin+(int)((base+to)/16));
                        if(start>=duration)break;
                        OfflineStream stream=recognizer.createStream();
                        try {
                            stream.acceptWaveform(from==0 && to==samples.length ? samples :
                                java.util.Arrays.copyOfRange(samples,from,to),16000);
                            recognizer.decode(stream);
                            String text=recognizer.getResult(stream).getText().trim();
                            if(text.codePoints().anyMatch(Character::isLetterOrDigit) && end>start)
                                lines.put(new JSONArray().put(start).put(end).put(text));
                        } finally {stream.release();}
                        from=to;
                    }
                }
            }
            if(audio!=null && audio.position()>0){
                guard.run();
                File tmp=new File(dir,"input.tmp"), result=new File(dir,"result.json");
                try(FileOutputStream out=new FileOutputStream(tmp)){
                    out.write(audio.array(),0,audio.position());
                }
                if(!tmp.renameTo(new File(dir,"input.pcm")))throw new IOException("ASR");
                long deadline=android.os.SystemClock.elapsedRealtime()+240000;
                while(!result.isFile()){
                    guard.run();
                    if(!dir.isDirectory() || android.os.SystemClock.elapsedRealtime()>deadline)throw new IOException("ASR");
                    Thread.sleep(100);
                }
                JSONArray rows=new JSONArray(new String(java.nio.file.Files.readAllBytes(result.toPath()),java.nio.charset.StandardCharsets.UTF_8));
                if(!result.delete())throw new IOException("ASR");
                for(int index=0;index<rows.length();index++){
                    JSONArray row=rows.getJSONArray(index);
                    int start=origin+row.getInt(0), end=Math.min(duration,origin+row.getInt(1));
                    if(start<end)lines.put(new JSONArray().put(start).put(end).put(row.getString(2)));
                }
            }
            return lines;
        } finally {
            if(codec!=null)codec.release();
            ex.release();
            if(vad!=null)vad.release();
            if(recognizer!=null)recognizer.release();
        }
    }
}
