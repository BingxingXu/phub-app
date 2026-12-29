#pragma once
// In-process playback of a single, licensed CENC MP4. The host owns the origin
// grant and the content license. No file path, network protocol or key discovery.
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <functional>
#include <limits>
#include <string>
extern "C" {
#include <libavformat/avformat.h>
#include <libavutil/encryption_info.h>
#include <libavutil/avstring.h>
#include <libavutil/opt.h>
}
#if LIBAVFORMAT_VERSION_MAJOR < 62
#error "PHUB_MEDIA_CLEARKEY requires FFmpeg 8 or newer with MOV decryption_keys"
#endif

namespace phub_media {

class ClearKeyMovie final {
public:
    static constexpr size_t kLimit = 64u << 20;
    ClearKeyMovie() = default;
    ClearKeyMovie(const ClearKeyMovie&) = delete;
    ClearKeyMovie& operator=(const ClearKeyMovie&) = delete;

    static bool Valid(const std::string& kid, const std::string& key) noexcept {
        auto hex = [](const std::string& s) {
            return s.size() == 32 && s.find_first_not_of("0123456789abcdefABCDEF") == std::string::npos;
        };
        return hex(kid) && hex(key);
    }
    bool Append(const uint8_t* data, size_t size) {
        return !started_ && data && size && encrypted_.Write(data, size);
    }
    // One attempt per session. Use on a worker. The caller retires this object on
    // revocation and rechecks authorization before every player read.
    bool Prepare(const std::string& kid, const std::string& key,
                 const std::function<bool()>& active) {
        if (started_) return false;
        started_ = true;
        if (!Valid(kid, key) || !active || !active() || !encrypted_.length) {
            encrypted_.Reset();
            return false;
        }
        // Validate the *entire* KID assignment before asking the MOV demuxer
        // to use a license. No default key, key rotation or clear fallback.
        char id[33] = {};
        for (size_t i = 0; i < 32; ++i) id[i] = static_cast<char>(av_tolower(kid[i]));
        ready_ = Run(id, nullptr, active) && active() && Run(id, key.c_str(), active)
              && playable_.length && active();
        encrypted_.Reset();
        if (!ready_) playable_.Reset();
        return ready_;
    }
    size_t Size() const { return ready_ ? playable_.length : 0; }
    size_t Read(uint64_t start, uint8_t* out, size_t count) const {
        if (!out || start >= Size()) return 0;
        return playable_.Copy(static_cast<size_t>(start), out, count);
    }
private:
    static void Wipe(void* address, size_t bytes) {
        volatile uint8_t* p = static_cast<volatile uint8_t*>(address);
        while (bytes--) *p++ = 0;
    }

    // Do not reallocate a contiguous plaintext movie during seeks or muxing.
    struct Pages {
        static constexpr size_t page = 65536;
        std::array<uint8_t*, kLimit / page> blocks{};
        size_t length = 0;
        size_t position = 0;
        bool failed = false;
        ~Pages() { Reset(); }
        void Reset() {
            for (auto& block : blocks) {
                if (!block) break;
                Wipe(block, page);
                av_freep(&block);
            }
            length = position = 0;
        }
        bool Write(const uint8_t* src, size_t n) {
            if (failed || n > kLimit - position) { failed = true; return false; }
            while (n) {
                auto& block = blocks[position / page];
                if (!block) block = static_cast<uint8_t*>(av_malloc(page));
                if (!block) { failed = true; return false; }
                size_t bytes = (std::min)(n, page - position % page);
                memcpy(block + position % page, src, bytes);
                src += bytes;
                position += bytes;
                n -= bytes;
                length = (std::max)(length, position);
            }
            return true;
        }
        size_t Copy(size_t pos, uint8_t* dst, size_t n) const {
            if (pos >= length) return 0;
            size_t count = (std::min)(n, length - pos);
            size_t left = count;
            while (left) {
                size_t bytes = (std::min)(left, page - pos % page);
                memcpy(dst, blocks[pos / page] + pos % page, bytes);
                dst += bytes;
                pos += bytes;
                left -= bytes;
            }
            return count;
        }
        static int ReadAt(void* opaque, uint8_t* data, int n) {
            auto& p = *static_cast<Pages*>(opaque);
            if (n <= 0) return AVERROR(EINVAL);
            size_t received = p.Copy(p.position, data, n);
            p.position += received;
            return received ? static_cast<int>(received) : AVERROR_EOF;
        }
        static int WriteAt(void* opaque, const uint8_t* data, int n) {
            auto& p = *static_cast<Pages*>(opaque);
            return n >= 0 && p.Write(data, n) ? n : AVERROR(ENOSPC);
        }
        static int64_t Seek(void* opaque, int64_t delta, int whence) {
            auto& p = *static_cast<Pages*>(opaque);
            whence &= ~AVSEEK_FORCE;
            if (whence == AVSEEK_SIZE) return static_cast<int64_t>(p.length);
            int64_t base = 0;
            if (whence == SEEK_CUR) base = static_cast<int64_t>(p.position);
            else if (whence == SEEK_END) base = static_cast<int64_t>(p.length);
            else if (whence != SEEK_SET) return AVERROR(EINVAL);
            if (delta < -base || delta > static_cast<int64_t>(p.length) - base) return AVERROR(EINVAL);
            p.position = static_cast<size_t>(base + delta);
            return base + delta;
        }
    };
    struct Session {
        AVFormatContext* src = nullptr;
        AVFormatContext* dst = nullptr;
        AVPacket* pkt = av_packet_alloc();
        AVIOContext* reader = nullptr;
        AVIOContext* writer = nullptr;
        ~Session() {
            av_packet_free(&pkt);
            if (src) avformat_close_input(&src);
            if (dst) avformat_free_context(dst);
            for (auto* io : {reader, writer}) if (io) {
                if (io->buffer) Wipe(io->buffer, io->buffer_size);
                av_freep(&io->buffer);
                avio_context_free(&io);
            }
        }
        static AVIOContext* Io(Pages& pages, bool writing) {
            constexpr int n = 32768;
            pages.position = 0;
            auto* b = static_cast<uint8_t*>(av_malloc(n));
            if (!b) return nullptr;
            auto* io = avio_alloc_context(b, n, writing, &pages, writing ? nullptr : Pages::ReadAt,
                                          writing ? Pages::WriteAt : nullptr, Pages::Seek);
            if (!io) av_free(b);
            return io;
        }
    };
    static bool Licensed(AVPacket* packet, const char* id) {
        size_t n = 0;
        auto* side = av_packet_get_side_data(packet, AV_PKT_DATA_ENCRYPTION_INFO, &n);
        if (!side) return false;
        auto* info = av_encryption_info_get_side_data(side, n);
        if (!info) return false;
        bool ok = info->scheme == MKBETAG('c','e','n','c') && info->key_id_size == 16 && info->key_id;
        constexpr char digits[] = "0123456789abcdef";
        for (size_t i = 0; ok && i < 16; ++i) {
            ok = digits[info->key_id[i] >> 4] == id[i*2] && digits[info->key_id[i] & 15] == id[i*2+1];
        }
        av_encryption_info_free(info);
        return ok;
    }
    bool Run(const char* id, const char* key, const std::function<bool()>& active) {
        Session job;
        auto& src = job.src;
        auto& dst = job.dst;
        src = avformat_alloc_context();
        const auto* mov = av_find_input_format("mov");
        if (!mov || !src || !job.pkt || encrypted_.failed || !(job.reader = Session::Io(encrypted_, false))) return false;
        src->pb = job.reader;
        src->flags |= AVFMT_FLAG_CUSTOM_IO;
        // Never run a codec parser over a protected sample during the ID check.
        if (!key) src->flags |= AVFMT_FLAG_NOPARSE | AVFMT_FLAG_NOFILLIN;
        src->max_streams = 2;
        src->max_index_size = 8u << 20;
        src->io_open = [](AVFormatContext*, AVIOContext**, const char*, int, AVDictionary**) {
            return AVERROR(EACCES);
        };
        AVDictionary* opts = nullptr;
        // This is the standard MOV demuxer's per-KID option. Never pass
        // credentials as a URL, file name, CLI argument or diagnostic.
        char license[66] = {};
        if (key) {
            memcpy(license, id, 32);
            license[32] = '=';
            memcpy(license + 33, key, 32);
            int result = av_dict_set(&opts, "decryption_keys", license, 0);
            Wipe(license, sizeof(license));
            if (result < 0) { av_dict_free(&opts); return false; }
        }
        int rc = avformat_open_input(&src, nullptr, mov, &opts);
        bool opened = rc >= 0 && !av_dict_count(opts);
        av_dict_free(&opts);
        if (!opened || !src->nb_streams || src->nb_streams > 2 || !active()) return false;
        if (key) {
            if (avformat_alloc_output_context2(&dst, nullptr, "mp4", nullptr) < 0 || !dst ||
                !(job.writer = Session::Io(playable_, true))) return false;
            dst->pb = job.writer;
            dst->flags |= AVFMT_FLAG_CUSTOM_IO;
        }
        const unsigned streams = src->nb_streams;
        int video = 0;
        for (unsigned i = 0; i < streams; ++i) {
            AVStream* s = src->streams[i];
            auto* params = s->codecpar;
            if (params->codec_type == AVMEDIA_TYPE_VIDEO) {
                if (params->codec_id != AV_CODEC_ID_H264 && params->codec_id != AV_CODEC_ID_HEVC) return false;
                ++video;
            } else if (params->codec_type != AVMEDIA_TYPE_AUDIO || params->codec_id != AV_CODEC_ID_AAC) return false;
            if (key) {
                AVStream* t = avformat_new_stream(dst, nullptr);
                if (!t || avcodec_parameters_copy(t->codecpar, params) < 0) return false;
                t->codecpar->codec_tag = 0;
                t->time_base = s->time_base;
            }
        }
        if (video != 1 || (key && avformat_write_header(dst, nullptr) < 0)) return false;
        size_t bytes = 0;
        unsigned seen = 0;
        unsigned packets = 0;
        while (active()) {
            auto* p = job.pkt;
            rc = av_read_frame(src, p);
            if (rc == AVERROR_EOF) {
                if (seen != ((1u << streams) - 1) || !active()) return false;
                if (!key) return true;
                if (av_write_trailer(dst) < 0) return false;
                avio_flush(job.writer);
                return !playable_.failed && !job.writer->error;
            }
            unsigned i = static_cast<unsigned>(p->stream_index);
            if (rc < 0 || i >= streams || src->nb_streams != streams || ++packets > 250000 ||
                p->size <= 0 || (p->flags & AV_PKT_FLAG_CORRUPT) ||
                (bytes += static_cast<size_t>(p->size)) > kLimit) return false;
            if (!key) {
                if (!Licensed(p, id)) return false;
            } else {
                size_t side = 0;
                if (av_packet_get_side_data(p, AV_PKT_DATA_ENCRYPTION_INFO, &side)) return false;
                av_packet_rescale_ts(p, src->streams[i]->time_base, dst->streams[i]->time_base);
                p->pos = -1;
                if (av_write_frame(dst, p) < 0) return false;
            }
            seen |= (1u << i);
            av_packet_unref(p);
        }
        return false;
    }
    Pages encrypted_, playable_;
    bool started_ = false;
    bool ready_ = false;
};
} // namespace phub_media
