package com.mydeepdesign.phub;

import android.media.*;
import android.graphics.Bitmap;
import android.util.Base64;
import java.io.*;
import java.util.function.Consumer;
import java.util.*;
import org.json.*;

final class VideoService {
    static final String ID="phub.video", VERSION="1.0.0";
    final File video,models;
    final int offset,duration;
    final Runnable guard;
    final Consumer<String> status;
    final ArrayList<Integer> anchors=new ArrayList<>();
    final JSONArray images=new JSONArray();
    VideoScenes scenes;
    final List<Integer> pts;
    JSONArray lines,gaps;
    int state;
    VideoService(File video,File models,List<Integer> pts,int offset,int duration,
                 Runnable guard,Consumer<String> status) {
        this.video=video;this.models=models;this.pts=pts;this.offset=offset;
        this.duration=duration;this.guard=guard;this.status=status;
    }
    void note(String text){ guard.run();status.accept(text); }
    JSONObject tool(String name,String desc,String schema)throws Exception {
        return new JSONObject().put("name",name).put("description",desc).put("inputSchema",new JSONObject(schema));
    }
    JSONObject handle(JSONObject req)throws Exception{
        String method=req.getString("method");
        guard.run();
        JSONObject result=new JSONObject();
        if(!"2.0".equals(req.getString("jsonrpc")))throw new IOException("rpc");
        switch(method){
            case "initialize":
                if(state!=0)throw new IOException("init");
                result.put("protocolVersion","2025-06-18").put("capabilities",new JSONObject("{tools:{}}"))
                  .put("serverInfo",new JSONObject("{name:'video',version:'1'}"));
                state=1;break;
            case "notifications/initialized":
                if(state!=1)throw new IOException("order");
                state=2;return result;
            case "tools/list":
                if(state!=2)throw new IOException("not initialized");
                result.put("tools",new JSONArray()
                 .put(tool("video_transcribe","Sherpa ASR，返回毫秒区间和台词，无参数","{type:'object',properties:{},additionalProperties:false}"))
                 .put(tool("video_inspect", "按对白和切镜选择1到12个画面时间times(ms)，可用focus指定一处高清细节(ms)",
                 "{type:'object',properties:{times:{type:'array',items:{type:'integer',minimum:0,maximum:"+duration+"},minItems:1,maxItems:12},focus:{type:'integer',minimum:0,maximum:"+duration+"}},required:['times'],additionalProperties:false}")));
                break;
            case "tools/call":
                JSONObject p=req.getJSONObject("params"),args=p.getJSONObject("arguments");
                String name=p.getString("name");
                note(name.equals("video_transcribe")?"识别对白与切镜":"按对白选帧");
                JSONObject data;
                if(name.equals("video_transcribe")&&state==2&&args.length()==0){
                    java.util.concurrent.FutureTask<VideoScenes> task=new java.util.concurrent.FutureTask<>(
                        ()->VideoScenes.scan(video.getPath(),offset,duration,guard));
                    new Thread(task,"video-scenes").start();
                    try {
                        lines=VideoAsr.transcribe(models,video,offset,duration,guard);
                    } finally { scenes=task.get(); }
                    gaps=new JSONArray();
                    int last=0;
                    for(int i=0;i<=lines.length();i++){
                        int end=i==lines.length()?duration:lines.getJSONArray(i).getInt(0);
                        if(end-last>=2000)gaps.put(new JSONArray().put(last).put(end));
                        if(i<lines.length())last=lines.getJSONArray(i).getInt(1);
                    }
                    data=new JSONObject().put("durationMs",duration).put("dialogue",lines).put("gaps",gaps).put("shots",new JSONArray(scenes.cuts));

                    note("本地识别 "+lines.length()+" 段，空白 "+gaps.length()+" 段");
                    state=3;
                }else if(name.equals("video_inspect") && state==3){
                    data=inspect(args); state=4;
                }else data=new JSONObject().put("error","工具阶段错误");
                result.put("structuredContent",data).put("isError",data.has("error"))
                  .put("content",new JSONArray().put(new JSONObject().put("type","text").put("text",data.toString())));
                break;
            default:throw new IOException("unknown method");
        }
        return new JSONObject().put("jsonrpc","2.0").put("id",req.get("id")).put("result",result);
    }
    // The model may quote durationMs itself as the closing shot. Sampling is half-open.
    static int sampleTime(int at,int duration)throws IOException {
        if(at<0 || at>duration || duration<=0)throw new IOException("视频时间越界");
        return Math.min(at,duration-1);
    }
    // Some models exceed maxItems by one. Reduce their proposals before any
    // decoding, retaining both ends. Never expand the frame or media budget.
    static List<Integer> pickTimes(JSONArray times,int duration)throws Exception {
        if(times.length()>64)throw new IOException("选帧范围错误");
        TreeSet<Integer> unique=new TreeSet<>();
        for(int i=0;i<times.length();i++){
            int t=times.optInt(i,-1);
            if(t>=0 && t<=duration)unique.add(sampleTime(t,duration));
        }
        if(unique.isEmpty())throw new IOException("没有可用的画面时间");
        List<Integer> valid=new ArrayList<>(unique);
        if(valid.size()<=12)return valid;
        List<Integer> picks=new ArrayList<>();
        for(int i=0;i<12;i++)picks.add(valid.get(i*(valid.size()-1)/11));
        return picks;
    }
    String nearbySpeech(int actual)throws Exception {
        for(int i=0;i<lines.length();i++){
            JSONArray row=lines.getJSONArray(i);
            if(row.getInt(0)>actual+350)break;
            if(row.getInt(1)>actual){
                String text=row.getString(2);
                return " · 附近语音（可能有误）"+text.substring(0,Math.min(text.length(),80));
            }
        }
        return "";
    }
    JSONObject inspect(JSONObject args)throws Exception{
        List<Integer> picks=pickTimes(args.getJSONArray("times"),duration);
        int requested=args.optInt("focus",-1);
        int focus=requested>=0 && requested<=duration ? sampleTime(requested,duration) : -1;
        // Add context inside the shot containing the most speech, away from its opening.
        int best=0,detail=-1;
        for(int start:scenes.cuts){
            Integer cut=scenes.cuts.higher(start);
            int end=cut==null?duration:cut;
            int speech=0;
            for(int i=0;i<lines.length();i++){
                JSONArray line=lines.getJSONArray(i);
                speech+=Math.max(0,Math.min(end,line.getInt(1))-Math.max(start,line.getInt(0)));
            }
            if(speech>best && speech>=6000){
                best=speech;
                detail=start+(end-start)*2/3;
            }
        }
        TreeMap<Integer,Boolean> selected=scenes.select(picks,focus,detail,duration);
        scenes.samples.clear();
        MediaMetadataRetriever retriever=new MediaMetadataRetriever();
        JSONArray frames=new JSONArray();
        try{
            retriever.setDataSource(video.getPath());
            for(int actual:selected.keySet()){
                guard.run();
                int idx=Collections.binarySearch(pts,actual+offset);
                if(idx<0)throw new IOException("帧时间不匹配");
                Bitmap src=retriever.getFrameAtIndex(idx);
                if(src==null)throw new IOException("取帧失败");
                int w=Math.min(src.getWidth(),selected.get(actual)?832:448);
                Bitmap small=Bitmap.createScaledBitmap(src,w,Math.max(1,w*src.getHeight()/src.getWidth()),true);
                ByteArrayOutputStream buf=new ByteArrayOutputStream();
                small.compress(Bitmap.CompressFormat.JPEG,85,buf);
                if(small!=src)small.recycle();
                src.recycle();
                int start=scenes.cuts.floor(actual);
                int anchor=actual-start<=400?start:actual;
                anchors.add(anchor);
                frames.put(new JSONArray().put(actual).put(anchor).put(w));
                images.put(new JSONObject().put("type","text").put("text","F"+anchors.size()+" "+anchor+"ms"+nearbySpeech(actual)));
                String url="data:image/jpeg;base64,"+Base64.encodeToString(buf.toByteArray(),Base64.NO_WRAP);
                images.put(new JSONObject().put("type","image_url").put("image_url",new JSONObject().put("url",url)));
            }
        }finally{retriever.release();}

        note("视觉分析 "+frames.length()+" 帧");
        return new JSONObject().put("frameCount",frames.length());
    }
    JSONObject timeline()throws Exception{
        guard.run();
        if(state!=4 || anchors.isEmpty())throw new IOException("备课未完成");
        return new JSONObject().put("anchors",new JSONArray(anchors)).put("shots",new JSONArray(scenes.cuts));
    }
    JSONObject finishTurn(JSONObject answer)throws Exception{
        guard.run();
        if(state!=4 || answer.has("error"))throw new IOException("备课未完成");
        // Only pre-timeline Rig libraries return the unprocessed model text.
        if(answer.has("text")){
            String text=answer.getString("text");
            return finish(new JSONObject(text.substring(text.indexOf('{'),text.lastIndexOf('}')+1)));
        }
        return chunk(answer.getString("summary"),answer.getJSONArray("narration"));
    }
    private JSONObject chunk(String summary,JSONArray rows)throws Exception{
        return new JSONObject().put("dialogue",lines).put("narration",rows)
            .put("summary",summary).put("frames",anchors.size()).put("shots",scenes.cuts.size());
    }
    private JSONObject finish(JSONObject result)throws Exception{
        guard.run();
        JSONArray cues=result.getJSONArray("cues"),rows=new JSONArray();
        if(state!=4 || cues.length()>64)throw new IOException("备课未完成");
        TreeMap<Integer,String> valid=new TreeMap<>();
        for(int i=0;i<cues.length();i++){
            JSONArray cue=cues.optJSONArray(i);
            if(cue==null || !(cue.opt(1) instanceof String))continue;
            String key=cue.optString(0).trim();
            if(!key.matches("[Ff]?[0-9]{1,2}"))continue;
            int id=Integer.parseInt(key.replaceFirst("^[Ff]",""));
            if(id<1 || id>anchors.size())continue;
            String text=cue.getString(1).trim().replaceAll("[\r\n]+"," ");
            if(!text.isEmpty() && text.length()<=120)valid.putIfAbsent(anchors.get(id-1),text);
        }
        if(valid.isEmpty())throw new IOException("没有有效的解说");
        for(int at:valid.keySet()){
            int next=at==valid.lastKey()?duration:valid.higherKey(at);
            Integer cut=scenes.cuts.higher(at);
            if(cut!=null)next=Math.min(next,cut);
            String text=valid.get(at);
            rows.put(new JSONArray().put(at).put(Math.min(at+4500,next)).put(text));
        }
        return chunk(result.getString("summary"),rows);
    }
}
