export function desktopRecording(
  getMedia: (constraints: MediaStreamConstraints)=>Promise<MediaStream>,
  makeCapture: (stream: MediaStream, emit: (chunk: Uint8Array)=>void, signal: AbortSignal)=>Promise<{stop():void}>
): {start():Promise<void>;finish():Blob;cancel():void}
