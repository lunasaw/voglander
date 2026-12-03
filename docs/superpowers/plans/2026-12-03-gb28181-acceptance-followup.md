# GB28181 acceptance follow-up
- Preserve the established SIP → RTP/PS → ZLM → operator WebRTC flow; fix validated signaling defects and exercise every available command in the simulator. Distinguish transport acknowledgments from device-side effects.
- Resolve HTTP-FLV and WebRTC from authenticated stream management without exposing ZLM admin HTTP.
- Record real ZLM GB28181 live streams on the single-site node, in segmented MP4 on a persistent private volume; serve only finalized files in channel scope, with expiring file-scoped playback grants and browser range requests. Device-side RecordInfo remains separate.
- Test each boundary and repeat at the product UI; attach direct evidence and limitations; target dev with preserved merge history.
