// Paste in the native tools JS cell after discovery and explicit display selection.
// Requires agclio_phone command support. Never emits UI text, IDs or snapshot tokens.
const expectedDisplay = null // Replace with the verified active display ID.
if (!Number.isInteger(expectedDisplay) || expectedDisplay < 0) throw Error("Set the verified display ID first.")
const rounds = 10
const clock = () => typeof performance !== "undefined" ? performance.now() : Date.now()
async function sample(profile) {
    const start = clock()
    const response = await tools.agclio_phone({action: "command", argv: ["tree", "--profile", profile]})
    const ms = clock() - start
    const body = typeof response === "string" ? response :
        response?.content?.map(item => item.text ?? "").join("\n") ?? ""
    const receipt = body.match(/^TreeProfile (important|hybrid) (.+)$/m)
    if (response?.isError || !receipt || receipt[1] !== profile || ms < 0)
        throw Error("Invalid profile response or clock. Stop sampling.")
    const stats = Object.fromEntries(receipt[2].split(" ").map(pair => pair.split("=")))
    const labels = [...body.matchAll(/^\[(?:bg\d+)?e\d+\] (.*)$/gm)].map(hit => hit[1])
    if (Number(stats.display) !== expectedDisplay || stats.truncated !== "false" ||
        !labels.length || labels.length !== Number(stats.rows)) throw Error("Display or coverage mismatch.")
    const metrics = {ms, rows: labels.length}
    for (const key of ["treeMs", "rootsMs", "childrenMs", "childCalls"]) {
        if (!Number.isFinite(Number(stats[key]))) throw Error("Missing timing or count.")
        metrics[key] = Number(stats[key])
    }
    return {metrics, labels}
}
function missing(reference, actual) {
    const remaining = [...actual]
    let count = 0
    for (const row of reference) {
        const i = remaining.indexOf(row)
        if (i < 0) count++
        else remaining.splice(i, 1)
    }
    return count
}
function summary(samples) {
    return Object.fromEntries(Object.keys(samples[0]).map(key => {
        const v = samples.map(s => s[key]).sort((a,b) => a-b)
        return [key, {median: (v[v.length/2-1]+v[v.length/2])/2, p95: v[Math.ceil(v.length*.95)-1]}]
    }))
}
const results = {hybrid: [], important: []}
const unmatched = []
for (const mode of Object.keys(results)) text({first: mode, ...(await sample(mode)).metrics})
for (let i = 0; i < rounds; i++) {
    for (const order of [["hybrid","important"],["important","hybrid"]]) {
        const pair = {}
        for (const mode of order) {
            const {metrics, labels} = await sample(mode)
            results[mode].push(metrics)
            pair[mode] = labels
        }
        unmatched.push(missing(pair.hybrid, pair.important))
    }
}
text({hybrid: summary(results.hybrid), important: summary(results.important), unmatched, results})
