class AvaNevisMicrophone extends AudioWorkletProcessor {
  constructor(options) {
    super();
    this.samples = new Int16Array(Math.round(16000 * (options.processorOptions?.packetSeconds ?? 4)));
    this.length = 0;
    this.quietSamples = 0;
    this.listening = true;
    // Accumulate exact integer fractions of the native audio clock across
    // callbacks. A 44.1/48 kHz device still feeds 16 kHz mono PCM to the API.
    this.weight = this.sum = 0;
    this.port.onmessage = ({ data }) => {
      const command = typeof data === "string" ? data : data?.command;
      if (!["resume", "pause", "stop"].includes(command)) return;
      this.listening = command === "resume";
      if (!this.listening) {
        if (this.weight >= sampleRate / 2) this.append(this.sum / this.weight);
        this.weight = this.sum = 0;
        this.flush();
        // Keep command acknowledgements distinct if a microphone disconnect
        // triggers stop while a pause is still waiting for its acknowledgement.
        this.port.postMessage(Number.isSafeInteger(data?.id) ? { flushed: data.id } : "flushed");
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

  append(value) {
    this.samples[this.length++] = Math.max(-32768, Math.min(32767, Math.round(value * 32768)));
    if (this.length === this.samples.length) this.flush();
  }

  process(inputs) {
    const input = inputs[0]?.[0];
    if (!this.listening || !input?.length) return true;
    let energy = 0;
    for (const sample of input) {
      energy += sample * sample;
      if (sampleRate === 16000) this.append(sample);
      else {
        let remaining = 16000;
        while (remaining > 0) {
          const width = Math.min(remaining, sampleRate - this.weight);
          this.sum += sample * width;
          this.weight += width;
          remaining -= width;
          if (this.weight >= sampleRate) {
            this.append(this.sum / sampleRate);
            this.sum = this.weight = 0;
          }
        }
      }
    }
    this.quietSamples = energy / input.length < 0.000144 ? this.quietSamples + input.length : 0;
    if (this.length >= 32000 && this.quietSamples >= sampleRate / 4) this.flush();
    return true;
  }
}

registerProcessor("avanevis-microphone", AvaNevisMicrophone);
