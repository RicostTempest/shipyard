// The ES2019 build also runs on browsers with AbortController but without these static methods.
if (typeof AbortSignal.timeout !== "function") {
  AbortSignal.timeout = (milliseconds) => {
    const controller = new AbortController();
    setTimeout(() => controller.abort(new DOMException("The operation timed out", "TimeoutError")), milliseconds);
    return controller.signal;
  };
}

if (typeof AbortSignal.any !== "function") {
  AbortSignal.any = (signals) => {
    const controller = new AbortController();
    const alreadyAborted = signals.find((signal) => signal.aborted);
    if (alreadyAborted) {
      controller.abort(alreadyAborted.reason);
      return controller.signal;
    }

    function abort(event: Event) {
      for (const signal of signals) signal.removeEventListener("abort", abort);
      controller.abort((event.currentTarget as AbortSignal).reason);
    }

    for (const signal of signals) signal.addEventListener("abort", abort);
    return controller.signal;
  };
}
