package com.clipvault.android.ui

/** Geometry-only drop preview. Uses non-translated row centers to avoid jitter. */
internal object ReorderPreviewPolicy {
    fun destination(sourceIndex:Int,pointerY:Float,centers:List<Float>):Int {
        if(sourceIndex !in centers.indices)return sourceIndex
        var result=sourceIndex
        if(pointerY>=centers[sourceIndex]) {
            for(i in sourceIndex+1 until centers.size)
                if(pointerY>=centers[i])result=i
        } else {
            for(i in sourceIndex-1 downTo 0)
                if(pointerY<=centers[i])result=i
        }
        return result
    }
    fun offset(index:Int,sourceIndex:Int,destination:Int,height:Int):Float = when {
        destination>sourceIndex && index in (sourceIndex+1)..destination -> -height.toFloat()
        destination<sourceIndex && index in destination until sourceIndex -> height.toFloat()
        else -> 0f
    }
}
