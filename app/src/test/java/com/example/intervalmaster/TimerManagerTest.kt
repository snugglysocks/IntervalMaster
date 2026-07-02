package com.example.intervalmaster

import org.junit.Assert.assertEquals
import org.junit.Test

class TimerManagerTest {

    @Test
    fun `transition from WARM_UP to INTERVAL`() {
        TimerManager.intervalSecs = 60
        val initialState = TimerState(phase = Phase.WARM_UP, timeLeftSeconds = 0)
        val nextState = TimerManager.transitionToNextPhase(initialState)
        
        assertEquals(Phase.INTERVAL, nextState.phase)
        assertEquals(60, nextState.timeLeftSeconds)
    }

    @Test
    fun `transition from INTERVAL to REST when reps remaining`() {
        TimerManager.restSecs = 30
        val initialState = TimerState(phase = Phase.INTERVAL, timeLeftSeconds = 0, currentRep = 1, totalReps = 2)
        val nextState = TimerManager.transitionToNextPhase(initialState)
        
        assertEquals(Phase.REST, nextState.phase)
        assertEquals(30, nextState.timeLeftSeconds)
    }

    @Test
    fun `transition from INTERVAL to COOL_DOWN when no reps remaining`() {
        TimerManager.coolDownSecs = 120
        val initialState = TimerState(phase = Phase.INTERVAL, timeLeftSeconds = 0, currentRep = 2, totalReps = 2)
        val nextState = TimerManager.transitionToNextPhase(initialState)
        
        assertEquals(Phase.COOL_DOWN, nextState.phase)
        assertEquals(120, nextState.timeLeftSeconds)
    }

    @Test
    fun `transition from REST to INTERVAL and increment rep`() {
        TimerManager.intervalSecs = 60
        val initialState = TimerState(phase = Phase.REST, timeLeftSeconds = 0, currentRep = 1, totalReps = 2)
        val nextState = TimerManager.transitionToNextPhase(initialState)
        
        assertEquals(Phase.INTERVAL, nextState.phase)
        assertEquals(60, nextState.timeLeftSeconds)
        assertEquals(2, nextState.currentRep)
    }

    @Test
    fun `transition from COOL_DOWN to FINISHED`() {
        val initialState = TimerState(phase = Phase.COOL_DOWN, timeLeftSeconds = 0)
        val nextState = TimerManager.transitionToNextPhase(initialState)
        
        assertEquals(Phase.FINISHED, nextState.phase)
        assertEquals(0, nextState.timeLeftSeconds)
        assertEquals(false, nextState.isRunning)
    }
}
