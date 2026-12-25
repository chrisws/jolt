/*
 * C/C++ debuggee for testing Jolt's debugging support.
 *
 * Mirrors the Java debuggee: main -> computeSum -> valueAt, with a loop and
 * inspectable locals. Build with debug symbols (see Makefile / ../README.md),
 * then launch via /api/debug/start or attach with gdbserver.
 */
#include <cstdio>

/** Double the element at index {@code i}. */
int valueAt(const int* data, int i) {
  return data[i] * 2;
}

/** Sum of {@code data[i] * 2} over {@code n} elements. */
int computeSum(const int* data, int n) {
  int sum = 0;
  for (int i = 0; i < n; i++) {
    sum += valueAt(data, i);
  }
  return sum;
}

int main() {
  int data[] = {3, 1, 4, 1, 5, 9, 2, 6};
  int n = static_cast<int>(sizeof(data) / sizeof(data[0]));
  int total = computeSum(data, n);
  printf("sum=%d\n", total);
  return 0;
}