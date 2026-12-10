package org.example.workload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WorkloadDriverTest {
  @Test
  fun parseWorkloadFactorDefaultsAndValidValues() {
    assertEquals(1.0, parseWorkloadFactor(null))
    assertEquals(1.0, parseWorkloadFactor(""))
    assertEquals(1.0, parseWorkloadFactor("   "))
    assertEquals(0.5, parseWorkloadFactor("0.5"))
    assertEquals(2.5, parseWorkloadFactor(" 2.5 "))
    assertEquals(10.0, parseWorkloadFactor("10"))
  }

  @Test
  fun parseWorkloadFactorRejectsInvalidValues() {
    for (invalid in listOf("0", "-1", "-0.5", "abc", "NaN", "Infinity", "-Infinity")) {
      assertThrows(IllegalArgumentException::class.java) {
        parseWorkloadFactor(invalid)
      }
    }
  }

  @Test
  fun workloadCountsDefaultFactorMatchesBaseline() {
    assertEquals(
      WorkloadCounts(
        registerOps = 20,
        setAdds = 30,
        setKeys = 6,
        greeterOps = 6,
        ingestionOps = 12,
        batchCount = 1,
        timeoutOps = 1,
        approvedWorkflows = 4,
        rejectedWorkflows = 3,
        pendingWorkflows = 4,
        timeoutWorkflows = 2,
        autoWorkflows = 1,
      ),
      WorkloadCounts.forFactor(1.0),
    )
  }

  @Test
  fun workloadCountsScaleUpAndDownWithMinimumOfOne() {
    assertEquals(
      WorkloadCounts(
        registerOps = 40,
        setAdds = 60,
        setKeys = 12,
        greeterOps = 12,
        ingestionOps = 24,
        batchCount = 2,
        timeoutOps = 2,
        approvedWorkflows = 8,
        rejectedWorkflows = 6,
        pendingWorkflows = 8,
        timeoutWorkflows = 4,
        autoWorkflows = 2,
      ),
      WorkloadCounts.forFactor(2.0),
    )

    assertEquals(
      WorkloadCounts(
        registerOps = 10,
        setAdds = 15,
        setKeys = 3,
        greeterOps = 3,
        ingestionOps = 6,
        batchCount = 1,
        timeoutOps = 1,
        approvedWorkflows = 2,
        rejectedWorkflows = 2,
        pendingWorkflows = 2,
        timeoutWorkflows = 1,
        autoWorkflows = 1,
      ),
      WorkloadCounts.forFactor(0.5),
    )

    assertEquals(
      WorkloadCounts(
        registerOps = 1,
        setAdds = 1,
        setKeys = 1,
        greeterOps = 1,
        ingestionOps = 1,
        batchCount = 1,
        timeoutOps = 1,
        approvedWorkflows = 1,
        rejectedWorkflows = 1,
        pendingWorkflows = 1,
        timeoutWorkflows = 1,
        autoWorkflows = 1,
      ),
      WorkloadCounts.forFactor(0.01),
    )
  }
}
