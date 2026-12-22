package com.shinpstudio.shogireviewoverlay
import org.junit.Assert.*
import org.junit.Test
class CpuOneMoveTest {
    val p=Sfen.parse(Sfen.INITIAL)
    private val s=CpuOneMove.Seen("fm.wars.shogiquest",3,CpuOneMove.Screen.VERIFIED_CPU_PLAY,4,900,p,Side.BLACK,false)
    private val q=CpuOneMove.Request(3,4,850,p,ShogiMove(Squares.fromUsi("7g"),Squares.fromUsi("7f")))
    private fun plan(a: CpuOneMove.Seen=s, r: CpuOneMove.Request=q, t:Long=1000L) =
        CpuOneMove.plan(a,r,CpuOneMove.Bounds(10,20,100,110),t)
    @Test fun validatedGeometry() {
        val ref=requireNotNull(plan())
        assertEquals(CpuOneMove.Tap(35f,85f),ref.from);assertEquals(CpuOneMove.Tap(35f,75f),ref.to)
        val flip=requireNotNull(plan(s.copy(reversed=true)))
        assertEquals(CpuOneMove.Tap(75f,45f),flip.from);assertEquals(CpuOneMove.Tap(75f,55f),flip.to)
    }
    @Test fun onlyProvenCpu() {
        CpuOneMove.Screen.entries.filter { it!=CpuOneMove.Screen.VERIFIED_CPU_PLAY }.forEach { assertNull(plan(s.copy(screen=it))) }
        assertNull(plan(s.copy(packageName="wrong")));assertNull(plan(s.copy(reversed=null)))
    }
    @Test fun noStaleOrChangedInput() {
        assertNull(plan(s.copy(window=5)));assertNull(plan(s.copy(revision=5)));assertNull(plan(s.copy(player=Side.WHITE)))
        assertNull(plan(s.copy(board=p.copy(ply=3))));assertNull(plan(t=2000L))
        assertNull(plan(r=q.copy(move=ShogiMove(q.move.to,requireNotNull(q.move.from)))))
    }
    @Test fun onlyOneConsumptionAndNoPopupGuess() {
        val one=CpuOneMove.Once(); val got=requireNotNull(plan()); assertTrue(one.take(got));assertFalse(one.take(got))
        assertTrue(one.take(got.copy(revision=5)))
        val b=Sfen.parse("4k4/9/9/2P6/9/9/9/9/4K4 b P 1")
        val a=s.copy(board=b)
        val f=Squares.fromUsi("7d");val d=Squares.fromUsi("7c")
        assertNull(plan(a,q.copy(analyzedBoard=b,move=ShogiMove(f,d))))
        assertNull(plan(a,q.copy(analyzedBoard=b,move=ShogiMove(f,d,promote=true))))
        assertNull(plan(a,q.copy(analyzedBoard=b,move=ShogiMove(null,Squares.fromUsi("2e"),drop=PieceType.PAWN))))
    }
}
