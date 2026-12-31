#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
// Synchronous mono PCM16 at 16 kHz. A nonzero sink result cancels the utterance.
typedef int (*PhubSpeechSink)(void*, const int16_t*, int);
int phub_ltvox(const char* root, const char* text, size_t length, PhubSpeechSink sink, void* context);
// Resume only when both media identities and the canonical plan match.
// Plan = sound bit followed by sorted, unique 64-byte lowercase digests.
// A journal belongs to one analysis thread. Track 0 is brightness, 1..32
// are selected extensions in digest order. Label buffers hold 241 bytes.
int phub_analysis_plan(const char* video,const char* audio,char* out,size_t capacity);
void* phub_analysis_open(const char* video,const char* audio,const char* plan,int64_t duration,int resume);
// Seal before publishing the curve file, commit immediately afterwards.
// The old slot remains current until that file is replaced atomically.
int phub_events_begin(void* journal,int slot);
int phub_events_seal(void* journal);
void phub_events_commit(void* journal,int has_audio);
void phub_analysis_close(void* journal);
int phub_analysis_read(void* journal,int track,int64_t ms,double* value,char* label);
int phub_analysis_write(void* journal,int track,int64_t ms,double value,const char* label);
void phub_audio_resume(void* job,void* journal);
// Video audio analysis. Feed mono PCM16 at 16 kHz, then finish once with
// space for 3*bins floats (activity, voice, whisper). Always close the job.
void* phub_audio_open(const char* root, int64_t start_ms);
int phub_audio_push(void* job, const int16_t* pcm, int samples);
int phub_audio_finish(void* job, int64_t duration_ms, float* tracks, int bins);
void phub_audio_close(void* job);
// Mono PCM16 at 16 kHz, at most 90 seconds per read. A null text is a
// cancellation check. A zero callback return stops this synchronous call.
typedef int (*PhubDialogue)(void*, int start_ms, int end_ms, const char* text);
void* phub_transcript_open(const char* root);
int phub_transcript_read(void* job,const int16_t* pcm,int count,PhubDialogue emit,void* context);
void phub_transcript_close(void* job);
// Native video Rig adapter. Requests are bounded JSON. Never pass JPEG data
// or API secrets through this channel.
typedef ptrdiff_t (*PhubVideoExchange)(void*,const uint8_t*,size_t,uint8_t*,size_t);
int phub_video_prep_enabled(void);
ptrdiff_t phub_video_chunk(const uint8_t* input,size_t length,void* context,
                           PhubVideoExchange callback,uint8_t* output,size_t capacity);
// Native-only model repository. Only reviewed pack IDs resolve to files.
typedef struct {
  int enabled, installed, downloading, percent, failed, mib;
} PhubVoiceState;
typedef int (*PhubFetchVoice)(const char* url, int64_t offset, int64_t size, void* transfer);
// Metadata strings are immutable for the lifetime of the process. Empty
// titles designate projectors, which cannot themselves be selected for chat.
typedef struct {
  const char *id, *name, *title, *digest;
  int64_t bytes;
  int projector;
} PhubWeight;
PhubWeight phub_weight_info(int index);
int phub_weight_count(void);
// Null rows restores the private cache. Network rows contain only validated
// decimal versions, sizes and lowercase hex revisions and digests.
int phub_weight_catalog(const char* root, const char* rows);
PhubVoiceState phub_weight_state(int index);
int phub_weight_start(int index);
// Reserve a main weight and its missing projector under one cancel/progress handle.
int phub_weight_start_bundle(int index);
void phub_weight_cancel(void);
// Only model weights use the Rust verifier. Both callbacks are synchronous.
typedef int (*PhubVerifyWeight)(const char* path, int64_t bytes, const char* sha256,
                                void* context, int (*active)(void*));
void phub_weight_install(const char* root, int index, PhubVerifyWeight verify, PhubFetchVoice fetch);
PhubVoiceState phub_voice_state(const char* root, const char* mode);
int phub_voice_start(const char* mode);
void phub_voice_cancel(const char* mode);
void phub_voice_install(const char* root, const char* mode, PhubFetchVoice fetch);
int phub_voice_write(void* transfer, const uint8_t* bytes, size_t size);
typedef int (*PhubVoiceOutput)(void* context, const int16_t* pcm, int samples, int rate);
int phub_voice_render(const char* root, const char* assets, const char* mode, const char* text,
                      const char* transcript, const uint8_t* reference, size_t bytes,
                      PhubVoiceOutput output, void* context);
#ifdef __cplusplus
}
#endif
