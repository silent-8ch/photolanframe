package dd.p4u1.photowall.desktop

import dd.p4u1.photowall.core.Hash

/**
 * Where a picture stands with drift off (desktop host only): instead of always centring the
 * picture, it lands at a random spot along the direction it has room to move in, fixed per picture
 * (`image.rev`). A picture with the wall's shape has no room and stays centred.
 * The view's pan (`view.cx`/`cy` away from 0.5) still shifts it from there.
 */
object StartSpot {
    const val SALT_X = 7001
    const val SALT_Y = 7002

    /** The view centre to hand to `Motion.place` for picture [rev]; written to [out] as cx, cy. */
    fun view(vcx: Double, vcy: Double, rev: Long, out: DoubleArray) {
        out[0] = Hash.hash(rev.toInt(), SALT_X) + (vcx - 0.5)
        out[1] = Hash.hash(rev.toInt(), SALT_Y) + (vcy - 0.5)
    }
}
