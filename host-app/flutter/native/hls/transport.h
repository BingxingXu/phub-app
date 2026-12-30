#pragma once
#include "playlist.h"
#include <cstring>
#include <string_view>
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
// Use the host's offline FFmpeg build. The only input is an already
// authorized in-memory TS or ADTS segment. No protocols, demuxer probing or keys.
extern "C" {
#include <libavformat/avformat.h>
#include <libavutil/opt.h>
#include <libavcodec/bsf.h>
}
namespace phub::hls {
class Transport {
  AVFormatContext *input_=nullptr,*output_=nullptr;
  AVIOContext *io_=nullptr;
  AVBSFContext *aac_=nullptr;
  AVPacket *packet_=nullptr;
  std::string_view bytes_;
  static int Read(void* opaque,uint8_t* dst,int count) {
    auto& data=static_cast<Transport*>(opaque)->bytes_;
    if (data.empty()) return AVERROR_EOF;
    size_t n=std::min(size_t(count),data.size());
    std::memcpy(dst,data.data(),n);
    data.remove_prefix(n);
    return int(n);
  }
  static int Deny(AVFormatContext*,AVIOContext**,const char*,int,AVDictionary**) {
    return AVERROR(EACCES);
  }
 public:
  Transport()=default;
  Transport(const Transport&)=delete;
  Transport& operator=(const Transport&)=delete;
  ~Transport() {
    if (input_) avformat_close_input(&input_);
    if (io_) { av_freep(&io_->buffer); avio_context_free(&io_); }
    if (output_) {
      if (output_->pb) {
        uint8_t* data=nullptr;
        avio_close_dyn_buf(output_->pb,&data);
        av_free(data);
      }
      avformat_free_context(output_);
    }
    av_bsf_free(&aac_);
    av_packet_free(&packet_);
  }
  std::string Fragment(const std::string& ts,bool audioOnly,bool videoOnly) {
    bytes_=ts;
    auto buffer=static_cast<uint8_t*>(av_malloc(32768));
    Check(buffer);
    io_=avio_alloc_context(buffer,32768,0,this,Read,nullptr,nullptr);
    if (!io_) { av_free(buffer); Check(false); }
    input_=avformat_alloc_context();
    Check(input_);
    input_->pb=io_;
    input_->flags|=AVFMT_FLAG_CUSTOM_IO;
    input_->io_open=Deny;
    input_->max_streams=8;
    bool adts=audioOnly && (ts.substr(0,3)=="ID3" || uint8_t(ts.front())==0xff);
    auto demuxer=av_find_input_format(adts ? "aac" : "mpegts");
    Check(demuxer && avformat_open_input(&input_,nullptr,demuxer,nullptr)>=0);
    Check(avformat_find_stream_info(input_,nullptr)>=0 && input_->nb_streams<=8);
    Check(avformat_alloc_output_context2(&output_,nullptr,"mp4",nullptr)>=0 && output_);
    Check(avio_open_dyn_buf(&output_->pb)>=0);
    Check(av_opt_set(output_->priv_data,"use_editlist","0",0)>=0);
    Check(av_opt_set(output_->priv_data,"movflags","delay_moov+default_base_moof+frag_custom+skip_trailer",0)>=0);
    int tracks[8]={};
    bool video=false,audio=false;
    for (unsigned i=0;i<input_->nb_streams;++i) {
      auto params=input_->streams[i]->codecpar;
      if (!audioOnly && params->codec_id==AV_CODEC_ID_H264) { Check(!video); video=true; }
      else if (!videoOnly && params->codec_id==AV_CODEC_ID_AAC) { Check(!audio); audio=true; }
      else continue;
      auto out=avformat_new_stream(output_,nullptr);
      Check(out && avcodec_parameters_copy(out->codecpar,params)>=0);
      if (params->codec_id==AV_CODEC_ID_AAC) {
        auto filter=av_bsf_get_by_name("aac_adtstoasc");
        Check(filter && av_bsf_alloc(filter,&aac_)>=0);
        aac_->time_base_in=input_->streams[i]->time_base;
        Check(avcodec_parameters_copy(aac_->par_in,params)>=0 && av_bsf_init(aac_)>=0);
      }
      out->codecpar->codec_tag=0;
      out->time_base=input_->streams[i]->time_base;
      tracks[i]=out->index+1;
    }
    Check((audioOnly ? audio : video) && avformat_write_header(output_,nullptr)>=0);
    packet_=av_packet_alloc();
    Check(packet_);
    int rc=0;
    int64_t audioTime=0;
    while ((rc=av_read_frame(input_,packet_))>=0) {
      int i=packet_->stream_index;
      Check(i>=0 && i<8);
      if (tracks[i]) {
        if (input_->streams[i]->codecpar->codec_id==AV_CODEC_ID_AAC)
          Check(aac_ && av_bsf_send_packet(aac_,packet_)>=0 && av_bsf_receive_packet(aac_,packet_)>=0);
        packet_->stream_index=tracks[i]-1;
        av_packet_rescale_ts(packet_,input_->streams[i]->time_base,
                             output_->streams[packet_->stream_index]->time_base);
        if (adts) {
          // Raw AAC has no container timestamps. Use sample durations on the
          // MP4 track clock, then rebase the fragment on its playlist time.
          if (!packet_->duration) {
            // The final ADTS segment may be just one frame. The demuxer
            // cannot estimate its duration from a subsequent packet.
            auto stream=output_->streams[packet_->stream_index];
            auto params=stream->codecpar;
            Check(params->sample_rate>0);
            packet_->duration=av_rescale_q(params->frame_size>0 ? params->frame_size : 1024,
                                         AVRational{1,params->sample_rate},stream->time_base);
          }
          Check(packet_->duration>0 && packet_->duration<=INT64_MAX-audioTime);
          packet_->pts=packet_->dts=audioTime;
          audioTime+=packet_->duration;
        }
        Check(av_interleaved_write_frame(output_,packet_)>=0);
      }
      av_packet_unref(packet_);
    }
    Check(rc==AVERROR_EOF && av_write_trailer(output_)>=0);
    uint8_t* data=nullptr;
    int size=avio_get_dyn_buf(output_->pb,&data);
    Check(size>0 && size<=(32<<20));
    return std::string(reinterpret_cast<char*>(data),size_t(size));
  }
};
}  // namespace phub::hls
#endif
