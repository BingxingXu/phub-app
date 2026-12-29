// {"apiVersion":2,"id":"demo.dark-scene","version":"1.0.0","name":"暗场提示","hook":"frames.analyze","permissions":["video.frames.read"],"intervalMs":10000,"output":{"id":"dark","kind":"event","name":"暗场提示"}}
export function createService() {
  return {
    methods: {
      analyze({ frame }) {
        const { width, height, rgb } = frame
        // Keep the cost bounded even on the largest allowed thumbnail.
        const pixels = width * height
        const stride = Math.ceil(pixels / 25)
        let total = 0
        let count = 0
        for (let i = 0; i < pixels; i += stride) {
          const offset = i * 6
          const color = parseInt(rgb.slice(offset, offset + 6), 16)
          const red = color >> 16
          const green = (color >> 8) & 255
          const blue = color & 255
          total += 2126 * red + 7152 * green + 722 * blue
          count++
        }
        return total < count * 10000 * 36 ? { text: '画面较暗' } : {}
      }
    }
  }
}
