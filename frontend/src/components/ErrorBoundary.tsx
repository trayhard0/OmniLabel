import React, { Component, ErrorInfo, ReactNode } from "react";

interface Props {
  children: ReactNode;
}

interface State {
  hasError: boolean;
  error: Error | null;
}

export class ErrorBoundary extends Component<Props, State> {
  public state: State = {
    hasError: false,
    error: null,
  };

  public static getDerivedStateFromError(error: Error): State {
    return { hasError: true, error };
  }

  public componentDidCatch(error: Error, errorInfo: ErrorInfo) {
    console.error("Uncaught error in React component tree:", error, errorInfo);
  }

  public render() {
    if (this.state.hasError) {
      return (
        <div className="min-h-screen bg-[#f3f4f6] text-gray-900 flex items-center justify-center p-6">
          <div className="max-w-md w-full bg-white border border-gray-300 rounded-md p-6 text-center">
            <div className="w-10 h-10 rounded-full bg-red-50 border border-red-200 text-red-700 mx-auto flex items-center justify-center mb-4 text-lg font-bold">
              !
            </div>
            <h2 className="text-base font-bold text-gray-900 mb-2">Something went wrong</h2>
            <p className="text-xs text-gray-700 mb-4 leading-relaxed font-mono bg-gray-50 p-3 rounded border border-gray-200 text-left break-words">
              {this.state.error?.message || "An unexpected error occurred."}
            </p>
            <button
              onClick={() => {
                this.setState({ hasError: false, error: null });
                window.location.reload();
              }}
              className="px-4 py-2 text-xs font-medium text-white bg-[#1b2a4a] hover:bg-[#111c33] rounded"
            >
              Reload
            </button>
          </div>
        </div>
      );
    }

    return this.props.children;
  }
}
