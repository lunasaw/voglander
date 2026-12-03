export function diagnose({sip, rtp, ready, frame}) {
  if (!sip) return 'NO_SIP_ANSWER';
  if (!rtp) return 'NO_RTP';
  if (!ready) return 'NO_ZLM_STREAM';
  return frame ? 'FIRST_FRAME' : 'NO_FRAME';
}
