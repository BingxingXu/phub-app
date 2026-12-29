// {"apiVersion":2,"id":"demo.voice-level","version":"1.0.0","name":"人声提示","hook":"audio.ready","permissions":["video.audio.read"],"intervalMs":6000,"output":{"id":"level","kind":"curve","name":"人声提示"}}
export function createService() {
  return {
    methods: {
      analyze({ audio }) {
        // The host supplies only completed, authorized scores, never raw audio.
        if (typeof audio.voice !== 'number') return { value: 0, label: '无采样' }
        return audio.voice >= 0.5
          ? { value: audio.voice, label: '有人声' }
          : { value: audio.voice }
      },
    },
  }
}
