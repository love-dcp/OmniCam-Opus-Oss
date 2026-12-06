/* Tilt-shift capture for the X8U (PKJ110) engine: make tiltShiftProcess initialise itself.
 *
 * The X8U camera has the tilt-shift mode (entry, preview blur band, adjust handle), and its preview
 * decision now routes a tilt-shift capture to a chain that contains aps_algo_tilt_shift and no
 * HybridRaw. The capture then dies in libAlgoInterface:
 *
 *   F DEBUG: #00 pc 0x1b7c670  libAlgoInterface.so (tiltShiftProcess(AlgoProcessData*)+884)
 *   signal 11, fault addr 0x10, "Cause: null pointer dereference"
 *
 * At +884 the function does `ldr x8, [x9, #0x10]` where x9 is the module-level TiltShift handle at
 * .bss 0x3b6bdc8, then `blr x8` -- a call into the TiltShiftBokeh library loaded by
 * tiltSiftLoadLib(). That handle is only created by tiltShiftRegister(); the engine never calls it
 * for a capture whose algorithm list came from the decision tree (it registers from the preview
 * chain, which does its tilt-shift in GL and has no aps_algo_tilt_shift node). So the handle stays
 * NULL and the capture crashes instead of blurring.
 *
 * tilt_entry replaces the first instruction of tiltShiftProcess (paciasp). When the handle is still
 * NULL it calls tiltShiftRegister(x0) once -- register mallocs the handle, dlopens
 * libCaptureBokeh.so and resolves TiltShiftBokeh -- then replays the displaced instructions and
 * jumps back to 0x1b7c304. If register still leaves the handle NULL (library missing) the function
 * returns -1 instead of taking the camera process down.
 *
 * --defsym inputs: tilt_global, tilt_register, tilt_body.
 */
    .text
    .balign 4
    .global tilt_entry

tilt_entry:
    stp   x29, x30, [sp, #-0x20]!
    mov   x29, sp
    str   x0, [sp, #0x10]            /* AlgoProcessData*, the argument register does not survive the call */
    adrp  x9, tilt_global
    ldr   x9, [x9, :lo12:tilt_global]
    cbnz  x9, tilt_resume
    bl    tilt_register
    adrp  x9, tilt_global
    ldr   x9, [x9, :lo12:tilt_global]
    cbz   x9, tilt_fail
tilt_resume:
    ldr   x0, [sp, #0x10]
    ldp   x29, x30, [sp], #0x20
    paciasp                          /* the two displaced instructions */
    stp   x29, x30, [sp, #-0x50]!
    b     tilt_body
tilt_fail:
    mov   w0, #-1
    ldp   x29, x30, [sp], #0x20
    ret
