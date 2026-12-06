#pragma once

namespace hdr_master {

// A style with an HDR master (Style::hdrTail) writes it into the capture's LMT as full-range HLG P010. This rewrites HDRTransform's
// SDR NV21 output and 1/2 RGB888 GainMap from that input, with the tail of the look the frame's own LMT was baked for.
void afterMasterTransform(void *in, void *out, void *param, void *bufs);

}  // namespace hdr_master
