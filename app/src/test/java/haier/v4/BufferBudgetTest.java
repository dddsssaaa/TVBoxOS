package haier.v4;

import static org.junit.Assert.*;

import org.junit.Test;

public class BufferBudgetTest {
  private static final int M = BufferBudget.MIB;

  @Test
  public void pressureDisablesSpeculation() {
    assertEquals(0, BufferBudget.limit(true, 50 * M, 32 * M));
    assertEquals(0, BufferBudget.limit(false, 6 * M, 32 * M));
    assertEquals(0, BufferBudget.limit(false, 35 * M, 8 * M));
    assertEquals(0, BufferBudget.ahead(0));
  }

  @Test
  public void lighterOfHeapAndSystemWins() {
    assertEquals(M, BufferBudget.limit(false, 9 * M, 24 * M));
    assertEquals(M, BufferBudget.limit(false, 23 * M, 10 * M));
    assertEquals(1, BufferBudget.ahead(M));
    assertEquals(2, BufferBudget.ahead(BufferBudget.limit(false, 14 * M, 24 * M)));
    assertEquals(4 * M, BufferBudget.limit(false, 1024 * M, 128 * M));
    assertEquals(3, BufferBudget.ahead(4 * M));
  }
}
