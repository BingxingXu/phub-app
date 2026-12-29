package com.mydeepdesign.phub;

import android.graphics.Rect;
import android.media.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.*;

final class VideoScenes {
    final TreeMap<Integer,byte[]> samples=new TreeMap<>();
    final TreeSet<Integer> cuts=new TreeSet<>();

    static int difference(byte[] a,byte[] b){
        int sum=0;
        for(int i=0;i<a.length;i++)sum+=Math.abs((a[i]&255)-(b[i]&255));
        return sum/a.length;
    }
    void observe(int ms,Image image)throws IOException{
        if(image==null || samples.size()>=8000)throw new IOException("无法读取图像或帧数超限");
        Image.Plane y=image.getPlanes()[0];
        ByteBuffer buf=y.getBuffer();
        Rect r=image.getCropRect();
        byte[] grid=new byte[800];
        for(int j=0;j<20;j++){
            int row=buf.position()+(r.top+(2*j+1)*r.height()/40)*y.getRowStride();
            for(int i=0;i<40;i++)
                grid[j*40+i]=buf.get(row+(r.left+(2*i+1)*r.width()/80)*y.getPixelStride());
        }
        if(samples.isEmpty() || (ms-cuts.last()>=300 && difference(samples.lastEntry().getValue(),grid)>=34))
            cuts.add(ms);
        samples.put(ms,grid);
    }
    static VideoScenes scan(String path,int offset,int duration,Runnable guard)throws IOException{
        VideoScenes scenes=new VideoScenes();
        MediaExtractor in=new MediaExtractor();
        MediaCodec codec=null;
        try{
            in.setDataSource(path);
            int t=0;
            while(!in.getTrackFormat(t).getString("mime").startsWith("video/"))t++;
            in.selectTrack(t);
            in.seekTo(offset*1000L,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            MediaFormat format=in.getTrackFormat(t);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            codec=MediaCodec.createDecoderByType(format.getString("mime"));
            codec.configure(format,null,null,0);
            codec.start();
            boolean eof=false;
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            long deadline=android.os.SystemClock.elapsedRealtime()+60000;
            while(true){
                guard.run();
                if(android.os.SystemClock.elapsedRealtime()>deadline)throw new IOException("解码超时");
                int i=eof?-1:codec.dequeueInputBuffer(1000);
                if(i>=0){
                    int n=in.readSampleData(codec.getInputBuffer(i),0);
                    eof=n<0 || in.getSampleTime()>(offset+duration+1000L)*1000L;
                    codec.queueInputBuffer(i,0,eof?0:n,eof?0:in.getSampleTime(),eof?MediaCodec.BUFFER_FLAG_END_OF_STREAM:0);
                    if(!eof)in.advance();
                }
                int k=codec.dequeueOutputBuffer(info,i>=0?0:2000);
                if(k<0)continue;
                try{
                    int ms=(int)(info.presentationTimeUs/1000)-offset;
                    if(ms>=duration)break;
                    if(info.size>0 && ms>=0){
                        try(Image image=codec.getOutputImage(k)){
                            scenes.observe(ms,image);
                        }
                    }
                }finally{codec.releaseOutputBuffer(k,false);}
                if((info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0)break;
            }
            if(scenes.samples.isEmpty())throw new IOException("没有画面");
            return scenes;
        }finally{
            if(codec!=null)codec.release();
            in.release();
        }
    }

    // Reserve close-ups and distribute opening frames before filling with motion.
    TreeMap<Integer,Boolean> select(List<Integer> times,int focus,int detail,int duration){
        TreeMap<Integer,Boolean> chosen=new TreeMap<>();
        if(focus>=0)add(chosen,focus,true);
        if(detail>=0)add(chosen,detail,true);
        // On very dense edits preserve a few explicit agent choices first.
        // Keep the visual round within the same twelve-frame budget as
        // video_inspect. Reserve slots for cuts across the whole window.
        final int limit=12;
        if(cuts.size()>limit-4){
            for(int t:times){
                if(chosen.size()>=6)break;
                add(chosen,t,false);
            }
        }
        List<Integer> starts=new ArrayList<>(cuts);
        int slots=Math.min(starts.size(),limit-chosen.size());
        for(int i=0;i<slots;i++){
            int start=starts.get(slots==1?0:i*(starts.size()-1)/(slots-1));
            Integer end=cuts.higher(start);
            add(chosen,start+Math.min(200,((end==null?duration:end)-start)/2),false);
        }
        for(int t:times){
            if(chosen.size()>=limit)break;
            add(chosen,t,false);
        }
        return chosen;
    }
    void add(TreeMap<Integer,Boolean> chosen,int time,boolean hd){
        Integer t=samples.floorKey(time);
        if(t==null)t=samples.firstKey();
        for(int prev:chosen.keySet()){
            if(cuts.floor(t).equals(cuts.floor(prev)) &&
                (Math.abs(t-prev)<450 || difference(samples.get(t),samples.get(prev))<4))return;
        }
        chosen.put(t,hd);
    }
}
