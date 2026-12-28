function createService(ctx) {
    let state = { ready: true };
    function snapshot() {
        return { ready: state.ready };
    }
    const methods = {
        getState() {
            return Promise.resolve(snapshot());
        },
        stop() {
            state = { ready: false };
            ctx.emit("stateChanged", snapshot());
            return Promise.resolve({});
        }
    };
    return {
        methods,
        onStart() {
            state = { ready: true };
            ctx.log("info", "mini-service started");
            ctx.emit("stateChanged", snapshot());
        },
        onStop(reason) {
            state = { ready: false };
            ctx.log("info", "mini-service stopped: " + reason);
        }
    };
}
export { createService };
