/*
 * Java debuggee for testing Jolt's debugging support.
 *
 * Scenario: main -> computeSum -> valueAt, with a loop and inspectable
 * locals. Compile, then attach with JDWP (see ../README.md) or launch via
 * the /api/debug/start endpoint.
 */
public class Debuggee {

  public static void main(String[] args) {
    int[] data = {3, 1, 4, 1, 5, 9, 2, 6};
    int total = computeSum(data);
    System.out.println("sum=" + total);
  }

  /** Sum of {@code data[i] * 2} over the array. */
  static int computeSum(int[] data) {
    int sum = 0;
    for (int i = 0; i < data.length; i++) {
      sum += valueAt(data, i);
    }
    return sum;
  }

  /** Double the element at index {@code i}. */
  static int valueAt(int[] data, int i) {
    return data[i] * 2;
  }
}