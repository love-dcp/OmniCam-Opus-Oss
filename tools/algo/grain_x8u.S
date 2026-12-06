/* Master grain for the X8U (PKJ110) engine, the same two-step design as grain_gate.S on the X9U.
 *
 * X8U's libAlgoInterface.so only enables the Meishe grain fields of the filter parameter struct for
 * a fixed list of stock filter cube names (DL_C_R3_80.bin, p4_1.cube.rgb.bin, ...). A capture with no
 * filter ("standard", filter_type empty) therefore reaches the filter node with grain off, and
 * doFilterProcessV2 skips that node entirely, so the app's filter_grain_amount never lands in the
 * JPEG.
 *
 * grain_join replaces the store of filter_grain_amount into the function's stack copy
 * (str s0, [sp, #0x70]). A negative amount -- the app's marker for "this capture has no stock grain"
 * -- is made positive, stored back, and written into the filter parameter struct (enable at +0x40,
 * amount at +0x44), which is exactly what the stock name blocks at 0x18eb4cc / 0x18eb75c / 0x18eb97c
 * do. Stock captures never send a negative amount and run the displaced store untouched.
 *
 * skip_gate replaces the empty-filter-type check of doFilterProcessV2 (cbnz w11 / cbnz x8): it reads
 * filter_grain_amount the way the function reads its other metadata, and processes the node without a
 * LUT when the amount is negative.
 *
 * grain_recipe replaces the name-length dispatch of setMesheFilterParam (lsr w10, w8, #1 at the second
 * chain). The colour film recipe -- grain type, colour ratio, highlight, midtones, shadows, roughness --
 * is only read, and only pushed to the effect, by the block the stock film names jump to (0x18eb8f0).
 * An empty filter name never reaches it, so 标准 would get the amount alone. With the marker amount
 * already in the parameter struct this branch runs that block too, so 标准 gets the same recipe as the
 * stock film filters.
 *
 * --defsym inputs: join_cont, skip_after, skip_process, skip_read_float, key_grain_amount,
 *                  recipe_entry, recipe_cont.
 */
    .text
    .balign 4
    .global grain_join
    .global grain_recipe
    .global skip_gate

/* setMesheFilterParam, 0x18eb170: str s0, [sp, #0x70] */
grain_join:
    str   s0, [sp, #0x70]
    fcmp  s0, #0.0
    b.pl  join_done
    cbz   x22, join_done
    fneg  s1, s0
    str   s1, [sp, #0x70]
    mov   w9, #1
    strb  w9, [x22, #0x40]
    str   s1, [x22, #0x44]
join_done:
    b     join_cont

/* setMesheFilterParam, 0x18eb774: lsr w10, w8, #1 -- the name-length dispatch of the second chain */
grain_recipe:
    cbz   x22, recipe_original
    ldrb  w9, [x23]
    cbnz  w9, recipe_original       /* a real filter name: the stock dispatch decides */
    ldr   s1, [x22, #0x44]
    fcmp  s1, #0.0
    b.le  recipe_original           /* no marker amount: nothing to do */
    add   x25, sp, #0x570           /* the block's string scratch (as the dispatch sets it) */
    str   x28, [sp, #0x68]
    b     recipe_entry
recipe_original:
    lsr   w10, w8, #1
    b     recipe_cont

/* doFilterProcessV2, 0x18f09fc: cbnz w11, <process> / cbnz x8, <process> */
skip_gate:
    cbnz  w11, skip_to_process
    cbnz  x8, skip_to_process
    mov   w9, #0x26
    strb  w9, [sp, #SKIP_STRING_SLOT]
    adrp  x9, key_grain_amount
    add   x9, x9, :lo12:key_grain_amount
    add   x2, sp, #(SKIP_STRING_SLOT + 1)
    ldr   w10, [x9]
    str   w10, [x2]
    ldr   w10, [x9, #4]
    str   w10, [x2, #4]
    ldr   w10, [x9, #8]
    str   w10, [x2, #8]
    ldr   w10, [x9, #0xc]
    str   w10, [x2, #0xc]
    ldr   w10, [x9, #0x10]
    str   w10, [x2, #0x10]
    ldr   x0, [x25, #0x110]
    add   x1, sp, #SKIP_STRING_SLOT
    mov   w2, wzr
    movi  d0, #0
    bl    skip_read_float
    fcmp  s0, #0.0
    b.mi  skip_to_process
    b     skip_after
skip_to_process:
    mov   w9, #1
    b     skip_process
