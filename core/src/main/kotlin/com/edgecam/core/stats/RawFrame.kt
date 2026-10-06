package com.edgecam.core.stats

import java.nio.ShortBuffer

/** Row-major unsigned 16-bit samples. The buffer may be a direct buffer. */
class RawFrame(val width: Int, val height: Int, val samples: ShortBuffer)

class Plane(val width: Int, val height: Int, val values: IntArray)
