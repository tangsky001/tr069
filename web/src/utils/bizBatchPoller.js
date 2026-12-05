/** 一批执行独立计时；不重叠轮询，销毁或达到总时限后不再接收迟到响应。 */
export function watchBizExecutions(rows, options) {
  const { fetchExecution, onComplete } = options
  const schedule = options.setTimer || setTimeout
  const cancel = options.clearTimer || clearTimeout
  const outcomes = rows.map(row => ({
    sn: row.sn,
    executionId: row.executionId,
    status: row.executionId == null ? 'fail' : 'pending',
    err: row.errorMsg || (row.executionId == null ? '未返回执行编号' : '')
  }))
  let stopped = false
  let nextTimer = null
  let deadlineTimer = null
  const stop = () => {
    stopped = true
    cancel(nextTimer)
    cancel(deadlineTimer)
  }
  const finish = () => {
    if (stopped) return
    stop()
    onComplete(outcomes)
  }
  const poll = async() => {
    nextTimer = null
    const updates = await Promise.all(outcomes.filter(row => row.status === 'pending').map(async row => {
      try {
        const response = await fetchExecution(row.executionId)
        const execution = response.data
        if (execution.status === 'success') {
          return { row, changes: { status: 'success', err: '' }}
        } else if (execution.status === 'fail' || execution.status === 'partial') {
          const err = execution.errorMessage || (execution.results || [])
            .filter(item => item.status === 'fail').map(item => item.message).filter(Boolean).join('；') ||
            (execution.status === 'partial' ? '部分成员下发失败' : '下发失败')
          return { row, changes: { status: 'fail', err }}
        }
        return { row, changes: {}}
      } catch (error) {
        return { row, changes: { err: (error && error.message) || '状态查询失败' }}
      }
    }))
    if (stopped) return
    updates.forEach(update => Object.assign(update.row, update.changes))
    if (outcomes.some(row => row.status === 'pending')) nextTimer = schedule(poll, 3000)
    else finish()
  }
  if (outcomes.some(row => row.status === 'pending')) {
    deadlineTimer = schedule(() => {
      outcomes.filter(row => row.status === 'pending').forEach(row => {
        row.status = 'timeout'
        row.err = row.err ? '等待执行结果超时；' + row.err : '等待执行结果超时'
      })
      finish()
    }, 10 * 60 * 1000)
    nextTimer = schedule(poll, 3000)
  } else {
    finish()
  }
  return stop
}
