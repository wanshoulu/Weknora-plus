package handler

import (
	"encoding/json"
	"io"
	"net/http"
	"strconv"

	apperrors "github.com/Tencent/WeKnora/internal/errors"
	"github.com/Tencent/WeKnora/internal/types"
	"github.com/Tencent/WeKnora/internal/types/interfaces"
	"github.com/gin-gonic/gin"
)

// GraphSearchHandler exposes a read-only JSON view of one authorized KB graph.
type GraphSearchHandler struct {
	kbHandler *KnowledgeBaseHandler
	service   interfaces.GraphSearchService
}

// NewGraphSearchHandler reuses the standard KB access resolver.
func NewGraphSearchHandler(kbHandler *KnowledgeBaseHandler, service interfaces.GraphSearchService) *GraphSearchHandler {
	return &GraphSearchHandler{kbHandler: kbHandler, service: service}
}

// Search godoc
// @Summary      查询知识图谱
// @Description  对单个授权知识库按实体名进行区分大小写的子串查询，返回实体、定向关系及仍然有效的来源分块。不调用模型，不影响默认检索。0 表示使用默认上限。
// @Tags         知识库
// @Accept       json
// @Produce      json
// @Param        id       path string                   true "知识库ID"
// @Param        agent_id query string                  false "共享智能体 ID"
// @Param        agent_source_tenant_id query integer   false "共享智能体来源空间"
// @Param        request  body types.GraphSearchRequest true "查询及结果上限"
// @Success      200 {object} handler.DataResponse{data=types.GraphSearchResult}
// @Failure      400 {object} apperrors.AppError "参数错误"
// @Failure      401 {object} apperrors.AppError "未登录"
// @Failure      403 {object} apperrors.AppError "无权访问知识库"
// @Failure      404 {object} apperrors.AppError "知识库不存在"
// @Failure      409 {object} apperrors.AppError "知识图谱未启用"
// @Failure      500 {object} apperrors.AppError "来源校验失败"
// @Failure      503 {object} apperrors.AppError "图谱服务不可用"
// @Security     Bearer
// @Security     ApiKeyAuth
// @Router       /knowledge-bases/{id}/graph-search [post]
func (h *GraphSearchHandler) Search(c *gin.Context) {
	kb, _, _, _, err := h.kbHandler.validateAndGetKnowledgeBase(c)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, 8<<10)
	decoder := json.NewDecoder(c.Request.Body)
	decoder.DisallowUnknownFields()
	var req types.GraphSearchRequest
	if err := decoder.Decode(&req); err != nil {
		_ = c.Error(apperrors.NewBadRequestError("Invalid graph query request"))
		return
	}
	// Reject trailing JSON rather than silently executing only the first query.
	if err := decoder.Decode(new(any)); err != io.EOF {
		_ = c.Error(apperrors.NewBadRequestError("Expected one graph query object"))
		return
	}
	if err := req.Normalize(); err != nil {
		_ = c.Error(apperrors.NewBadRequestError(err.Error()))
		return
	}
	result, err := h.service.Search(c.Request.Context(), kb, req)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": result})
}

// GetEntityGraph godoc
// @Summary      获取实体图谱
// @Description  返回单个授权知识库的原生实体关系图（LLM 抽取产物），供通用建图模式浏览。不调用模型。limit<=0 时使用服务端默认上限；结果可能被截断。
// @Tags         知识库
// @Produce      json
// @Param        id    path string true  "知识库ID"
// @Param        limit query int  false "节点上限，0 表示默认"
// @Success      200 {object} handler.DataResponse{data=types.EntityGraphResult}
// @Failure      400 {object} apperrors.AppError "参数错误"
// @Failure      401 {object} apperrors.AppError "未登录"
// @Failure      403 {object} apperrors.AppError "无权访问知识库"
// @Failure      404 {object} apperrors.AppError "知识库不存在"
// @Failure      409 {object} apperrors.AppError "知识图谱未启用"
// @Failure      503 {object} apperrors.AppError "图谱服务不可用"
// @Security     Bearer
// @Security     ApiKeyAuth
// @Router       /knowledge-bases/{id}/entity-graph [get]
func (h *GraphSearchHandler) GetEntityGraph(c *gin.Context) {
	kb, _, _, _, err := h.kbHandler.validateAndGetKnowledgeBase(c)
	if err != nil {
		_ = c.Error(err)
		return
	}
	limit := 0
	if raw := c.Query("limit"); raw != "" {
		parsed, parseErr := strconv.Atoi(raw)
		if parseErr != nil {
			_ = c.Error(apperrors.NewBadRequestError("limit must be an integer"))
			return
		}
		limit = parsed
	}
	result, err := h.service.EntityGraph(c.Request.Context(), kb, limit)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": result})
}

// Neighbors godoc
// @Summary      查询实体邻域
// @Description  返回单个授权知识库中指定实体在限定深度内的邻域子图。不调用模型。
// @Tags         知识库
// @Produce      json
// @Param        id    path string true  "知识库ID"
// @Param        name  query string true "实体名称"
// @Param        knowledge_id query string false "文档ID（同名实体消歧）"
// @Param        depth query int false "邻域深度，默认 1，最大 3"
// @Param        limit query int false "节点上限，默认 50，最大 200"
// @Success      200 {object} handler.DataResponse{data=types.GraphNeighborsResult}
// @Failure      400 {object} apperrors.AppError "参数错误"
// @Failure      401 {object} apperrors.AppError "未登录"
// @Failure      403 {object} apperrors.AppError "无权访问知识库"
// @Failure      404 {object} apperrors.AppError "知识库不存在"
// @Failure      409 {object} apperrors.AppError "知识图谱未启用"
// @Failure      503 {object} apperrors.AppError "图谱服务不可用"
// @Security     Bearer
// @Security     ApiKeyAuth
// @Router       /knowledge-bases/{id}/graph-neighbors [get]
func (h *GraphSearchHandler) Neighbors(c *gin.Context) {
	kb, _, _, _, err := h.kbHandler.validateAndGetKnowledgeBase(c)
	if err != nil {
		_ = c.Error(err)
		return
	}
	req := types.GraphNeighborsRequest{
		Name:        c.Query("name"),
		KnowledgeID: c.Query("knowledge_id"),
	}
	depth, ok := parseOptionalGraphInt(c, "depth")
	if !ok {
		return
	}
	limit, ok := parseOptionalGraphInt(c, "limit")
	if !ok {
		return
	}
	req.Depth = depth
	req.Limit = limit
	if err := req.Normalize(); err != nil {
		_ = c.Error(apperrors.NewBadRequestError(err.Error()))
		return
	}
	result, err := h.service.Neighbors(c.Request.Context(), kb, req)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": result})
}

// ShortestPath godoc
// @Summary      查询实体最短路径
// @Description  返回单个授权知识库中两个实体之间的最短无向路径，保留关系原始方向。不调用模型。
// @Tags         知识库
// @Produce      json
// @Param        id        path string true  "知识库ID"
// @Param        source    query string true "起点实体名称"
// @Param        target    query string true "终点实体名称"
// @Param        source_knowledge_id query string false "起点文档ID（同名实体消歧）"
// @Param        target_knowledge_id query string false "终点文档ID（同名实体消歧）"
// @Param        max_depth query int false "最大跳数，默认 3，最大 5"
// @Success      200 {object} handler.DataResponse{data=types.GraphPathResult}
// @Failure      400 {object} apperrors.AppError "参数错误"
// @Failure      401 {object} apperrors.AppError "未登录"
// @Failure      403 {object} apperrors.AppError "无权访问知识库"
// @Failure      404 {object} apperrors.AppError "知识库不存在"
// @Failure      409 {object} apperrors.AppError "知识图谱未启用"
// @Failure      503 {object} apperrors.AppError "图谱服务不可用"
// @Security     Bearer
// @Security     ApiKeyAuth
// @Router       /knowledge-bases/{id}/graph-path [get]
func (h *GraphSearchHandler) ShortestPath(c *gin.Context) {
	kb, _, _, _, err := h.kbHandler.validateAndGetKnowledgeBase(c)
	if err != nil {
		_ = c.Error(err)
		return
	}
	maxDepth, ok := parseOptionalGraphInt(c, "max_depth")
	if !ok {
		return
	}
	req := types.GraphPathRequest{
		Source:            c.Query("source"),
		Target:            c.Query("target"),
		SourceKnowledgeID: c.Query("source_knowledge_id"),
		TargetKnowledgeID: c.Query("target_knowledge_id"),
		MaxDepth:          maxDepth,
	}
	if err := req.Normalize(); err != nil {
		_ = c.Error(apperrors.NewBadRequestError(err.Error()))
		return
	}
	result, err := h.service.ShortestPath(c.Request.Context(), kb, req)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": result})
}

// Analytics godoc
// @Summary      查询图谱分析
// @Description  返回单个授权知识库实体图谱的度数排行、PageRank、社区及关系类型统计。不调用模型。
// @Tags         知识库
// @Produce      json
// @Param        id    path string true  "知识库ID"
// @Param        top_n query int false "排行上限，默认 10，最大 50"
// @Success      200 {object} handler.DataResponse{data=types.GraphAnalyticsResult}
// @Failure      400 {object} apperrors.AppError "参数错误"
// @Failure      401 {object} apperrors.AppError "未登录"
// @Failure      403 {object} apperrors.AppError "无权访问知识库"
// @Failure      404 {object} apperrors.AppError "知识库不存在"
// @Failure      409 {object} apperrors.AppError "知识图谱未启用"
// @Failure      503 {object} apperrors.AppError "图谱服务不可用"
// @Security     Bearer
// @Security     ApiKeyAuth
// @Router       /knowledge-bases/{id}/graph-analytics [get]
func (h *GraphSearchHandler) Analytics(c *gin.Context) {
	kb, _, _, _, err := h.kbHandler.validateAndGetKnowledgeBase(c)
	if err != nil {
		_ = c.Error(err)
		return
	}
	topN, ok := parseOptionalGraphInt(c, "top_n")
	if !ok {
		return
	}
	req := types.GraphAnalyticsRequest{TopN: topN}
	if err := req.Normalize(); err != nil {
		_ = c.Error(apperrors.NewBadRequestError(err.Error()))
		return
	}
	result, err := h.service.Analytics(c.Request.Context(), kb, req)
	if err != nil {
		_ = c.Error(err)
		return
	}
	c.JSON(http.StatusOK, gin.H{"success": true, "data": result})
}

func parseOptionalGraphInt(c *gin.Context, name string) (int, bool) {
	raw := c.Query(name)
	if raw == "" {
		return 0, true
	}
	parsed, err := strconv.Atoi(raw)
	if err != nil {
		_ = c.Error(apperrors.NewBadRequestError(name + " must be an integer"))
		return 0, false
	}
	return parsed, true
}
