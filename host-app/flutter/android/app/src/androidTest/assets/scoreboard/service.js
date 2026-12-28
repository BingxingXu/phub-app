function reject(message) {
    throw Object.assign(new Error(message), { code: "invalid_params" });
}
function createService(ctx) {
    let state = { score: 0, revision: 0, ready: true };
    function update(score, ready) {
        state = { score, revision: state.revision + 1, ready };
        ctx.emit("stateChanged", Object.assign({}, state));
    }
    return {
        methods: {
            getState() {
                return Object.assign({}, state);
            },
            setScore({ score, expectedRevision }) {
                if (!state.ready)
                    reject("scoreboard_stopped");
                if (expectedRevision !== state.revision)
                    reject("revision_mismatch");
                if (!Number.isInteger(score) || score < 0 || score > 999)
                    reject("invalid_score");
                update(score, true);
                return Object.assign({}, state);
            },
            stop() {
                if (state.ready)
                    update(state.score, false);
                return {};
            }
        }
    };
}
export { createService };
