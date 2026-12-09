class AvaNevisMicrophone extends AudioWorkletProcessor {
  constructor(options) {
    super();
    this.samples = new Int16Array(Math.round(sampleRate * (options.processorOptions?.packetSeconds ?? 4)));
    this.length = 0;
    this.quietSamples = 0;
    this.listening = true;
    this.port.onmessage = ({ data }) => {
      this.listening = data === "resume";
      if (!this.listening) {
        this.flush();
        this.port.postMessage("flushed");
      }
    };
  }

  flush() {
    if (this.length) {
      const packet = this.samples.slice(0, this.length).buffer;
      this.port.postMessage(packet, [packet]);
    }
    this.length = this.quietSamples = 0;
  }

  process(inputs) {
    const input = inputs[0]?.[0];
    if (!this.listening || !input?.length) return true;
    let energy = 0;
    for (const sample of input) {
      energy += sample * sample;
      this.samples[this.length++] = Math.max(-32768, Math.min(32767, Math.round(sample * 32768)));
      if (this.length === this.samples.length) this.flush();
    }
    this.quietSamples = energy / input.length < 0.000144 ? this.quietSamples + input.length : 0;
    if (this.length >= 2 * sampleRate && this.quietSamples >= sampleRate / 4) this.flush();
    return true;
  }
}

registerProcessor("avanevis-microphone", AvaNevisMicrophone);
