// SPDX-License-Identifier: GPL-3.0-or-later
// The per-pair state, shared by the stats, consistency, finalize and compose
// passes (std430; the Rust side mirrors it in lib.rs, PairState).
layout(std430, binding = 0) buffer State {
	uint mad_sum;      // sum of |a - b| on the small grey copies, 8-bit levels
	uint blk_max;      // largest 16 x 16-block mean difference at the flow base, levels x 256
	uint npix;         // small-copy pixels
	uint incons;       // flow pixels failing the forward-backward check (both directions)
	uint res_sum;      // sum of |I_ref(x) - I_other(x + flow)| x 256 (warp residual)
	uint dif_sum;      // sum of |I_ref(x) - I_other(x)| x 256 (no motion compensation)
	uint flow_n;       // flow pixels counted in the two sums
	uint l0_dif_sum;   // sum of |a - b| at the flow base, levels x 256
	uint l0_n;
	uint pad0, pad2;
	uint hist[64];     // 32-bin luma histograms of frame 0 and frame 1
	float mad;         // mean absolute difference, 0..1
	float hist_dist;   // Bhattacharyya distance of the histograms
	float cut_score;   // the prototype's scale: above 1.0 is a cut
	float incons_frac; // share of flow pixels failing the check
	float res_ratio;   // warp residual / plain difference: ~0.2 good flow, ~1 useless flow
	float mean_dif;    // mean plain difference, 8-bit levels
	uint cut;          // 1: hold the old frame, never morph
	uint repeat_frame; // 1: frame 1 repeats frame 0 (anime on twos / threes)
	float fallback;    // 0..1: how much of the plain blend to use (the guard)
	uint pad1;
} st;
