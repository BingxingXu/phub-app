// {"apiVersion":1,"id":"example.brightness","version":"1.0.0","name":"画面亮度","hook":"frames.analyze","permissions":["video.frames.read"],"intervalMs":10000}
export function createService() {
  return {
    methods: {
      analyze({ frame }) {
        // RGB888 pixels in row-major order, six hexadecimal digits per pixel.
        const { rgb, width, height } = frame
        let sum = 0
        for (let i = 0; i < rgb.length; i += 6) {
          const pixel = parseInt(rgb.slice(i, i + 6), 16)
          sum += 0.2126 * (pixel >> 16) +
            0.7152 * ((pixel >> 8) & 255) + 0.0722 * (pixel & 255)
        }
        const value = sum / (255 * width * height)
        return { value, label: value < 0.2 ? '暗场' : '' }
      }
    }
  }
}
